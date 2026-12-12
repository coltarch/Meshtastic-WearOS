/*
 * Copyright (c) 2026 Meshtastic LLC
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package org.meshtastic.core.nfc

import android.app.Activity
import android.nfc.FormatException
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.MifareClassic
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.nfc.tech.TagTechnology
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import co.touchlab.kermit.Logger
import java.io.IOException

@Composable
fun NfcScannerEffect(onResult: (String?) -> Unit, onNfcDisabled: (() -> Unit)? = null) {
    val context = LocalContext.current
    val activity = context as? Activity ?: return

    val nfcAdapter = remember { NfcAdapter.getDefaultAdapter(context) }
    val currentOnResult by rememberUpdatedState(onResult)
    val currentOnNfcDisabled by rememberUpdatedState(onNfcDisabled)

    DisposableEffect(nfcAdapter) {
        if (nfcAdapter == null) {
            onDispose {}
        } else if (!nfcAdapter.isEnabled) {
            currentOnNfcDisabled?.invoke()
            onDispose {}
        } else {
            val readerCallback = NfcAdapter.ReaderCallback { tag: Tag -> handleNfcTag(tag) { currentOnResult(it) } }

            val flags =
                (
                    NfcAdapter.FLAG_READER_NFC_A or
                        NfcAdapter.FLAG_READER_NFC_B or
                        NfcAdapter.FLAG_READER_NFC_F or
                        NfcAdapter.FLAG_READER_NFC_V or
                        NfcAdapter.FLAG_READER_NFC_BARCODE
                    )

            nfcAdapter.enableReaderMode(activity, readerCallback, flags, null)

            onDispose { nfcAdapter.disableReaderMode(activity) }
        }
    }
}

/**
 * Writes [url] (a Meshtastic shared-contact or channel-set URL) to the next NDEF tag tapped against the phone. Mirrors
 * [NfcScannerEffect]: keep it composed while a write is armed, dispose to disarm. [onResult] reports write success.
 */
@Composable
fun NfcWriterEffect(url: String, onResult: (Boolean) -> Unit, onNfcDisabled: (() -> Unit)? = null) {
    val context = LocalContext.current
    val activity = context as? Activity ?: return

    val nfcAdapter = remember { NfcAdapter.getDefaultAdapter(context) }
    val currentOnResult by rememberUpdatedState(onResult)
    val currentOnNfcDisabled by rememberUpdatedState(onNfcDisabled)

    DisposableEffect(nfcAdapter, url) {
        if (nfcAdapter == null) {
            // No NFC hardware: report failure so the armed write UI doesn't hang waiting for a tap.
            currentOnResult(false)
            onDispose {}
        } else if (!nfcAdapter.isEnabled) {
            currentOnNfcDisabled?.invoke()
            onDispose {}
        } else {
            val readerCallback = NfcAdapter.ReaderCallback { tag: Tag -> currentOnResult(writeNdefUrl(tag, url)) }

            val flags =
                (
                    NfcAdapter.FLAG_READER_NFC_A or
                        NfcAdapter.FLAG_READER_NFC_B or
                        NfcAdapter.FLAG_READER_NFC_F or
                        NfcAdapter.FLAG_READER_NFC_V
                    )

            nfcAdapter.enableReaderMode(activity, readerCallback, flags, null)

            onDispose { nfcAdapter.disableReaderMode(activity) }
        }
    }
}

private fun writeNdefUrl(tag: Tag, url: String): Boolean {
    val message = NdefMessage(NdefRecord.createUri(url))
    val ndef = Ndef.get(tag)
    // A tag that has never been NDEF-formatted exposes NdefFormatable and no Ndef: blank
    // Ultralight/Classic, or an NTAG whose capability container was zeroed. format() writes both.
    val formatable = if (ndef == null) NdefFormatable.get(tag) else null

    return when {
        ndef != null -> writeToNdef(ndef, message)

        formatable != null -> {
            if (formatAndWrite(formatable, message)) {
                true
            } else {
                // Some MIFARE Classic tags contain a valid NFC Forum NDEF layout but their
                // controller does not expose it through Android's Ndef API. In particular,
                // NdefFormatable uses the factory key and fails on NDEF sectors protected by
                // the NFC Forum MIFARE key. Retry through the standard MAD/NDEF sector keys.
                Logger.i { "Android NDEF formatting failed; trying MIFARE Classic NDEF write" }
                val written = writeMifareClassicNdef(tag, message)
                Logger.i { "MIFARE Classic NDEF write ${if (written) "succeeded" else "failed"}" }
                written
            }
        }

        MifareClassic.get(tag) != null -> writeMifareClassicNdef(tag, message)

        else -> {
            Logger.w { "Tag supports neither NDEF nor NDEF formatting" }
            false
        }
    }
}

private fun writeToNdef(ndef: Ndef, message: NdefMessage): Boolean = withTag(ndef) {
    when {
        !ndef.isWritable -> {
            Logger.w { "NDEF tag is read-only" }
            false
        }

        ndef.maxSize < message.byteArrayLength -> {
            Logger.w { "NDEF tag too small: ${ndef.maxSize} < ${message.byteArrayLength}" }
            false
        }

        else -> {
            ndef.writeNdefMessage(message)
            true
        }
    }
}

private fun formatAndWrite(formatable: NdefFormatable, message: NdefMessage): Boolean = withTag(formatable) {
    // format() lays down the capability container and the NDEF message in one pass; a tag too
    // small for the message fails here as IOException, so there is no maxSize to check first.
    formatable.format(message)
    Logger.i { "Formatted unformatted tag and wrote NDEF" }
    true
}

private val MIFARE_DEFAULT_KEY = ByteArray(6) { 0xFF.toByte() }
private val MIFARE_MAD_KEY =
    byteArrayOf(0xA0.toByte(), 0xA1.toByte(), 0xA2.toByte(), 0xA3.toByte(), 0xA4.toByte(), 0xA5.toByte())
private val MIFARE_NDEF_KEY =
    byteArrayOf(0xD3.toByte(), 0xF7.toByte(), 0xD3.toByte(), 0xF7.toByte(), 0xD3.toByte(), 0xF7.toByte())
private const val MIFARE_NDEF_AID = 0x03E1

private data class MifareNdefBlock(val sector: Int, val block: Int)

/** Writes an existing MIFARE Classic NDEF mapping without trying to format or unlock a Bambu tag. */
private fun writeMifareClassicNdef(tag: Tag, message: NdefMessage): Boolean {
    val mifare =
        MifareClassic.get(tag)
            ?: run {
                Logger.w { "MIFARE Classic NDEF fallback unavailable: Android did not expose MifareClassic" }
                return false
            }
    return withTag(mifare) {
        if (mifare.type != MifareClassic.TYPE_CLASSIC || mifare.sectorCount != 16) {
            Logger.w { "Tag is not a supported MIFARE Classic 1K NDEF tag" }
            return@withTag false
        }

        val sectors = readNdefSectors(mifare) ?: return@withTag false
        val blocks = mutableListOf<MifareNdefBlock>()
        sectors.forEach { sector ->
            val firstBlock = mifare.sectorToBlock(sector)
            repeat(mifare.getBlockCountInSector(sector) - 1) { offset ->
                blocks += MifareNdefBlock(sector, firstBlock + offset)
            }
        }

        val ndefBytes = message.toByteArray()
        val tlv =
            buildNdefTlv(ndefBytes)
                ?: run {
                    Logger.w { "MIFARE Classic NDEF capacity exceeded" }
                    return@withTag false
                }
        val capacity = blocks.size * MifareClassic.BLOCK_SIZE
        if (tlv.size > capacity) {
            Logger.w { "MIFARE Classic NDEF capacity exceeded: ${tlv.size} > $capacity" }
            return@withTag false
        }

        val data = ByteArray(capacity)
        tlv.copyInto(data)
        val blockData = blocks.mapIndexed { index, block ->
            block to data.copyOfRange(index * MifareClassic.BLOCK_SIZE, (index + 1) * MifareClassic.BLOCK_SIZE)
        }

        // Invalidate the old TLV while replacing the message, then publish the new TLV first.
        val first = blockData.firstOrNull() ?: return@withTag false
        if (!authenticateNdefSector(mifare, first.first.sector)) {
            Logger.w { "MIFARE Classic NDEF write authentication failed for sector ${first.first.sector}" }
            return@withTag false
        }
        mifare.writeBlock(first.first.block, first.second.copyOf().also { it[0] = 0 })

        blockData.drop(1).forEach { (block, bytes) ->
            if (!authenticateNdefSector(mifare, block.sector)) {
                Logger.w { "MIFARE Classic NDEF write authentication failed for sector ${block.sector}" }
                return@withTag false
            }
            mifare.writeBlock(block.block, bytes)
        }
        if (!authenticateNdefSector(mifare, first.first.sector)) {
            Logger.w { "MIFARE Classic NDEF write authentication failed for sector ${first.first.sector}" }
            return@withTag false
        }
        mifare.writeBlock(first.first.block, first.second)

        val verified =
            readNdefData(mifare, blocks)
                ?: run {
                    Logger.w { "MIFARE Classic NDEF read-back authentication failed" }
                    return@withTag false
                }
        if (!verified.contentEquals(data)) {
            Logger.w { "MIFARE Classic NDEF verification failed" }
            return@withTag false
        }
        Logger.i { "Wrote NDEF using MIFARE Classic NDEF sectors" }
        true
    }
}

/** Reads MAD1 and returns only sectors allocated to the NFC Forum NDEF application. */
private fun readNdefSectors(mifare: MifareClassic): List<Int>? {
    if (!authenticateMifareSector(mifare, 0, MIFARE_MAD_KEY, MIFARE_DEFAULT_KEY)) {
        Logger.w { "MIFARE Classic MAD authentication failed; tag is not a standard NDEF mapping" }
        return null
    }

    val madBlock1 = mifare.readBlock(mifare.sectorToBlock(0) + 1)
    val madBlock2 = mifare.readBlock(mifare.sectorToBlock(0) + 2)
    val info = madBlock1[1].toInt() and 0xFF
    val aidBytes = madBlock1.copyOfRange(2, 16) + madBlock2
    val crcInput = byteArrayOf(info.toByte()) + aidBytes
    if ((madBlock1[0].toInt() and 0xFF) != mifareMadCrc8(crcInput)) {
        Logger.w { "MIFARE Classic MAD checksum is invalid" }
        return null
    }

    val sectors =
        (1 until mifare.sectorCount).filter { sector ->
            val aidOffset = (sector - 1) * 2
            (((aidBytes[aidOffset].toInt() and 0xFF) shl 8) or (aidBytes[aidOffset + 1].toInt() and 0xFF)) ==
                MIFARE_NDEF_AID
        }
    if (sectors.isEmpty()) {
        Logger.w { "MIFARE Classic MAD has no NDEF data sectors" }
        return null
    }
    return sectors
}

private fun authenticateNdefSector(mifare: MifareClassic, sector: Int): Boolean =
    authenticateMifareSector(mifare, sector, MIFARE_NDEF_KEY, MIFARE_DEFAULT_KEY)

private fun authenticateMifareSector(mifare: MifareClassic, sector: Int, vararg keys: ByteArray): Boolean =
    keys.any { key ->
        mifare.authenticateSectorWithKeyA(sector, key)
    }

private fun readNdefData(mifare: MifareClassic, blocks: List<MifareNdefBlock>): ByteArray? {
    val result = ByteArray(blocks.size * MifareClassic.BLOCK_SIZE)
    blocks.forEachIndexed { index, block ->
        if (!authenticateNdefSector(mifare, block.sector)) return null
        mifare.readBlock(block.block).copyInto(result, index * MifareClassic.BLOCK_SIZE)
    }
    return result
}

private fun buildNdefTlv(message: ByteArray): ByteArray? {
    val header =
        when {
            message.size < 0xFF -> byteArrayOf(0x03, message.size.toByte())

            message.size <= 0xFFFF ->
                byteArrayOf(0x03, 0xFF.toByte(), (message.size shr 8).toByte(), message.size.toByte())

            else -> return null
        }
    return header + message + byteArrayOf(0xFE.toByte())
}

private fun mifareMadCrc8(bytes: ByteArray): Int {
    var crc = 0xC7
    bytes.forEach { value ->
        crc = crc xor (value.toInt() and 0xFF)
        repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x1D) and 0xFF else (crc shl 1) and 0xFF }
    }
    return crc
}

/** Connects [tech], runs [block], and always closes. Reports every failure mode as `false`. */
private inline fun withTag(tech: TagTechnology, block: () -> Boolean): Boolean = try {
    tech.connect()
    block()
} catch (e: IOException) {
    Logger.w(e) { "Error writing NDEF tag" }
    false
} catch (e: FormatException) {
    Logger.w(e) { "Malformed NDEF message" }
    false
} catch (e: SecurityException) {
    // The framework invalidates a Tag handle once the tag leaves the field, and every call here
    // then throws this rather than IOException. Letting it escape strands the caller's armed-write
    // UI with no result, so it reports as an ordinary write failure.
    Logger.w(e) { "Tag went out of range before the write completed" }
    false
} finally {
    closeQuietly(tech)
}

private fun handleNfcTag(tag: Tag, onResult: (String?) -> Unit) {
    val ndef = Ndef.get(tag) ?: return
    try {
        ndef.connect()
        ndef.ndefMessage?.records?.firstNotNullOfOrNull { it.toUri()?.toString() }?.let(onResult)
    } catch (e: IOException) {
        Logger.w(e) { "Error reading NDEF tag" }
    } catch (e: SecurityException) {
        // Runs on a binder thread, so an escaping exception takes the process with it.
        Logger.w(e) { "Tag went out of range before the read completed" }
    } finally {
        closeQuietly(ndef)
    }
}

/** Closes [tech], swallowing the failures a stale tag handle produces. */
private fun closeQuietly(tech: TagTechnology) {
    try {
        tech.close()
    } catch (e: IOException) {
        Logger.w(e) { "Error closing NDEF" }
    } catch (e: SecurityException) {
        Logger.w(e) { "Tag already gone when closing NDEF" }
    }
}
