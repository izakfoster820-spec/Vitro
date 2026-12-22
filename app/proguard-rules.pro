# Vitro release R8 rules.
#
# Strike 7 verification confirmed that `assembleRelease` succeeds with zero missing
# rules and zero manual keep rules required:
# - `VitroApp`, `MainActivity`, and `VitroWallpaperService` are kept by AGP's manifest
#   merger rules (`aapt_rules.txt`).
# - `kotlinx.serialization` serializers (including `VitroDestination`, `Manifest`,
#   `ActiveConfig`, `WallpaperStatus`, and `VitroSettings`) are preserved by library
#   consumer rules and `VitroNavSavedStateConfiguration`.
