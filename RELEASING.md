# Releasing

- `VERSION` holds the major.minor number (for example `1.0`). Change it by hand for bigger releases.
- Every build on `main` gets version name `MAJOR.MINOR.<run number>` (for example `1.0.57`) and version code `10000 + run number`, so each build is newer than the one before and installs over it without uninstalling.
- A push to `main` builds a signed release APK, creates the git tag `v1.0.57` and a GitHub Release with the APK attached.
- Builds on other branches only produce a test APK artifact, no tag and no release.
- The APK is always signed with the private key stored in the GitHub secrets `RELEASE_KEYSTORE_BASE64`, `RELEASE_STORE_PASSWORD`, `RELEASE_KEY_ALIAS` and `RELEASE_KEY_PASSWORD`. Keep a backup of that keystore file: without it no update can ever be installed over an existing install.
