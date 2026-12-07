# Google Play launch plan

## Release changes completed in source

- App and library modules compile against API 36; the app targets API 36.
- App version is `1.0.1` (`versionCode = 2`).
- Android 8–9 declare `WRITE_EXTERNAL_STORAGE` only through API 28 and explain the runtime request before asking.
- Android 10+ publish files to the public Downloads collection with `MediaStore`.

## Store listing draft

**Title:** Universal Downloader

**Short description:** Manage downloads from supported file hosts, with a queue, resume, and organized storage.

**Full description:**

Universal Downloader brings supported file-host links and direct downloads into one place. Paste or share a link, preview supported albums, choose files, and follow progress in your queue.

- Queue downloads and control active transfers.
- Resume transfers when the server supports it.
- Save to the public Downloads folder or choose a folder you control.
- Organize files by provider, album, or date.
- Review completed downloads, verify available integrity information, and open or share files.
- Configure supported provider credentials in the app when a provider requires them.

Provider websites can change their formats and availability. Some links may require an account, may be unavailable in your region, or may not be supported. Use the app only for files you have permission to download.

## Before submitting

- Export the new vector launcher mark as a 512 × 512 Play listing icon. Prepare the Play feature graphic and real-device screenshots.
- Test API 26, 28, 29, 33, 35, and 36 on physical devices or emulators. Cover fresh install, upgrade, permission denial, shared links, SAF, MediaStore, disk full, process restart, and bulk delete.
- Run the Play pre-launch report, fix crashes and ANRs, and inspect accessibility, contrast, and large-font layouts.
- Publish an in-app privacy policy and complete the Play Data safety form after auditing all direct and transitive dependencies. The app stores queue/history/library information locally, sends download URLs and request headers to the selected provider or file host, and stores configured credentials using Android Keystore-backed encryption. Confirm these details against the final release build before declaring data practices.
- Complete Play Console app content, target audience, content rating, and app access declarations. Provide reviewer instructions for any gated provider flow.
- Configure Play App Signing and a protected upload key. Build and upload a signed Android App Bundle (`.aab`); the current unsigned release APK is not a Play upload artifact.
- The current build produced `app-release.aab`, but it is unsigned because this workspace has no release upload key configured. Do not upload until it is signed with the key registered for Play App Signing.
- Start with internal testing, then closed testing, before a staged production rollout. Check Android Vitals after each rollout and address user-reported failures promptly.

## Listing assets and quality evidence

- App icon: 512 × 512 PNG, no Play badge or store-rating text.
- Feature graphic: 1,024 × 500 PNG or JPEG.
- Screenshots: capture the current app on a real device; show paste/share, album selection, queue progress, and organized library.
- Keep a release checklist with tested Android versions, test results, known provider limitations, privacy disclosures, and the exact uploaded bundle/version code.

## References

- [Google Play target API requirements](https://support.google.com/googleplay/android-developer/answer/11926878)
- [Android core app quality guidelines](https://developer.android.com/docs/quality-guidelines/core-app-quality)
- [Android Vitals](https://developer.android.com/google/play/vitals)
- [Google Play User Data and Data safety policy](https://support.google.com/googleplay/android-developer/answer/10144311)
- [Create and set up a Play app](https://support.google.com/googleplay/android-developer/answer/9859152)
