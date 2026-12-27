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
