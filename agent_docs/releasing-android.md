# Releasing the Android apps

How to make signed release builds of Drive, Calendar, Docs, Notes, Sheets, Slides, Photos and Photos
for TV, and get them onto a Play Store test track (wcherry/neutrino#401).

## 1. Make the upload key, once

One key signs what is uploaded for every app. Google keeps the key that phones check ("Play App
Signing"), so a lost upload key can be replaced; still, treat it as a secret.

```sh
mkdir -p ~/.neutrino && chmod 700 ~/.neutrino
$(/usr/libexec/java_home -v 17)/bin/keytool -genkeypair -keystore ~/.neutrino/android-upload.jks \
  -alias upload -keyalg RSA -keysize 4096 -validity 9125 -dname "CN=Neutrino"
```

Then `~/.neutrino/android-signing.properties` (`chmod 600`):

```properties
storeFile=android-upload.jks
storePassword=…
keyAlias=upload
keyPassword=…
```

`storeFile` is looked up beside the properties file. `NEUTRINO_ANDROID_SIGNING` can name a properties
file somewhere else. Back both files up somewhere that isn't this computer, such as a password manager.
Never put either in a repository.

`gradle/release-signing.gradle` reads the file, and every app applies it. Without the file, release
builds work and are unsigned.

## 2. Build

Raise `versionCode` in the app's `build.gradle.kts` first: Play refuses one it has seen. Then, in the
app's repository, with `JAVA_HOME` set to a JDK 17:

```sh
./gradlew :core:test :app:bundleRelease      # Photos also has :tv:bundleRelease
```

Upload `app/build/outputs/bundle/release/app-release.aab`. To put the same code on a phone by cable, use
`:app:assembleRelease` and `adb install app/build/outputs/apk/release/app-release.apk`. A debug build
already on the phone has to be uninstalled first, because it has another signature.

## 3. Play Console

For each app: create it under its application id (below), accept Play App Signing, upload the bundle
to **Internal testing**, and add the testers. Play also asks for a privacy policy address, the data
safety form and a content rating.

| App | Application id |
|---|---|
| Drive | `com.neutrino.drive` |
| Calendar | `com.neutrino.calendar` |
| Docs | `com.neutrino.docs` |
| Notes | `com.neutrino.notes` |
| Sheets | `com.neutrino.sheets` |
| Slides | `com.neutrino.slides` |
| Photos | `com.neutrino.photos` |
| Photos for TV | `com.neutrino.photos.tv` |

An application id can never be changed after the first upload.

Things Play reviews by hand, so expect questions: Calendar's exact alarms and background location
(arrival reminders), and access to all photos in Photos and Drive (backup).

## 4. App links

Play Console › the app › App signing shows two SHA-256 fingerprints. Put the **app signing key's** in
`static/assetlinks.json` in `wcherry/neutrino`, and the upload key's as well if builds installed by
cable should open links. Links open in the browser until the server serves that file.

## 5. Before promoting a build

Work through the "Not verified" list in the app's own `agent_docs/android-port.md`, on a real phone
against the hosted server: the app lock with a fingerprint, scanning a code with the camera, typing
with the phone's own keyboard, and background backup.
