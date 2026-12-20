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
package org.meshtastic.wear;

import com.google.android.gms.common.data.DataHolder;
import com.google.android.gms.wearable.DataEvent;
import com.google.android.gms.wearable.DataEventBuffer;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;

/** Java preserves the Play Services bridge implementation of EntityBuffer.getEntry. */
public final class TestEventBuffer extends DataEventBuffer {
    public List<DataEvent> events = Collections.emptyList();
    public int releaseCount;

    public TestEventBuffer() {
        super(DataHolder.empty(0));
    }

    @Override
    public Iterator<DataEvent> iterator() {
        return events.iterator();
    }

    @Override
    public void release() {
        releaseCount++;
        super.release();
    }
}
