# Releasing

- `VERSION` holds the major.minor number (for example `1.0`). Change it by hand for bigger releases.
- Every build on `main` gets version name `MAJOR.MINOR.<run number>` (for example `1.0.57`) and version code `10000 + run number`, so each build is newer than the one before and installs over it without uninstalling.
- A push to `main` builds a signed release APK, creates the git tag `v1.0.57` and a GitHub Release with the APK attached.
- Builds on other branches only produce a test APK artifact, no tag and no release.
- The APK is always signed with the private key stored in the GitHub secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. Keep a backup of that keystore file: without it no update can ever be installed over an existing install.

- After every successful build on `main` the workflow deletes all older releases (and their tags) and all older workflow runs, so only the newest APK stays. The run that did the cleanup is removed by the next build.
- In the app: Settings, Logs shows the app log (errors and crashes are always saved). Export log shares the file, Save to Downloads stores it on the phone. Turn on Detailed logging to also record every server request.
