# Wear builds

The watch and phone need matching application IDs and signing certificates for the Wear Data Layer. The committed
module selects the FOSS debug ID. Before building a different identity, stamp a disposable checkout:

```sh
# Match a Google debug phone.
python3 scripts/stamp-wear-build.py 2.8.6 29323487 google dev
./kotlin build -m wear -p android

# Match a release phone. Use the release's actual version and version code.
python3 scripts/stamp-wear-build.py 2.8.6 29323487 foss release
./kotlin build -m wear -p android -v release
```

Use `foss` or `google` to select the version label. Both release flavors use `com.geeksville.mesh`; their signed watch
and phone artifacts must use the same release certificate. The release build is unsigned until signed with the
project's release key. Debug builds also need a matching debug certificate on the phone and watch. Stamping changes
`wear/module.yaml`; do not commit the stamped values. `scripts/stamp-build.sh` stamps Wear as FOSS alongside the phone;
stamp it again with `google` when building the Google debug watch. The release workflow does not publish a Wear APK.

## Message notification recovery

The watch saves pending row IDs before posting. Recovery requires a freshly permission-confirmed snapshot and
retries only eligible pending rows still present in that snapshot. A matching active Android notification is
evidence that its rows were posted. During a merge in the same database and privacy generation, the watch checks
receipts under the previous namespace before committing the new one.

- If posting was interrupted and the matching notification is already gone, for example after dismissal, the watch
  can alert again. Android's post call also gives no confirmation that the watch made a sound or vibrated.
- A pending row that leaves the recent-message window before retry is dropped. Recovering it would require a
  permission-checked way to fetch rows outside the snapshot.
- The first snapshot after a restore establishes a quiet baseline. A new arrival included in that snapshot can
  miss its alert. A merge can also absorb an as-yet-unseen arrival at or below the merge boundary. Distinguishing
  those arrivals from history would require more information from the phone.
