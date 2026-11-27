# TecCalls Recorder

A simple, open Android voice recorder. After each recording it asks **where you
want it saved** — keep it on the phone, or send it to any email you choose.

## What it does

- **On first launch it asks once: where should recordings go?**
  - **Keep on phone only** — files stay in the app's own Music folder.
  - **Email the recording, then remove it from phone** — you enter your Gmail, a
    Google App Password, and the address recordings go to. Every new recording is
    emailed on its own as the full `.m4a` file, then deleted from the phone to
    save space. If sending fails, the file is kept so nothing is lost — and a
    **background task retries it automatically whenever the phone has internet,
    even with the app closed**, deleting each one as soon as it sends. Nothing
    piles up and you never delete by hand.

### Long recordings

- Gmail limits one email to 25 MB (after encoding), so a recording larger than
  ~18 MB is **split into numbered parts** (`name.part01`, `name.part02`, …) and
  each part is emailed separately. The original is deleted only once **every**
  part has sent.
- To play a split recording, save all its parts and join them in order — each
  email includes the exact command:
  - Windows: `copy /b "name.part01"+"name.part02"+... "name.m4a"`
  - Mac/Linux: `cat "name.m4a".part* > "name.m4a"`

### Background sending

- Uses Android **WorkManager** with a "needs internet" rule. It wakes up on its
  own (about every 15 minutes, Android's minimum) and right after a new recording,
  and only runs when a connection is available.
- On phones that aggressively kill background apps (Tecno, Infinix, Xiaomi, etc.),
  turn **off battery optimisation** for TecCalls and allow **auto-start**, or the
  system may delay the background sends.
- You can change this anytime with the **Settings** button on the main screen.
- Tap **Record** to start, **Stop** to finish.
- Tapping a recording in the list emails that one now (or opens the share sheet
  if you haven't set up auto-email).
- Recordings are stored as `.m4a` files in the app's own Music folder.

### About the auto-email

- It sends from **your own Gmail** over SMTP using a **Google App Password** you
  create (Google account → Security → App passwords) — never your main password.
- The password is kept only on your phone and is used only to talk to Gmail.
- Each time a recording is sent, the app posts a **notification** so a send is
  never silent. The app keeps its real name and icon — nothing is hidden.

## Honest limitation (please read)

This records through the **microphone**. On Android 10 and newer, Google blocks
every third-party app from capturing the actual phone-call audio stream — only
the built-in system dialer can reach it. So:

- It works for **voice memos** and **speakerphone** calls (it hears both sides
  through the speaker and mic).
- It cannot cleanly capture a normal, non-speaker call — no third-party app can,
  which is also why apps like Cube ACR are hit-or-miss.

This app does nothing in secret: it has a normal icon, a normal name, and it only
sends a recording when *you* tap "Send to email" and pick the address.

## How to build the APK

You need **Android Studio** (free): <https://developer.android.com/studio>

1. Open Android Studio → **Open** → pick this `TecCallsRecorder` folder.
2. Let it sync (it downloads Gradle and the libraries the first time).
3. **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. When it finishes, click **locate** — the file is
   `app/build/outputs/apk/debug/app-debug.apk`.
5. Copy that APK to your phone and open it to install (allow "install from
   unknown sources" when asked).

From a terminal instead: `./gradlew assembleDebug` (Android Studio installs the
Gradle wrapper on first open).

## Get the APK without installing anything (cloud build)

If you don't want to install Android Studio, let GitHub build it for you:

1. Create a free account at <https://github.com> and click **New repository**
   (name it anything, e.g. `teccalls`).
2. Upload this whole `TecCallsRecorder` folder's contents to the repo — the
   easiest way is **Add file → Upload files** and drag everything in (make sure
   `settings.gradle.kts` and the `.github` folder land at the top level).
3. Go to the **Actions** tab. The **Build TecCalls APK** workflow runs
   automatically (or click **Run workflow**).
4. When it finishes (green tick), open the run and download **TecCalls-debug-apk**
   from the **Artifacts** section. Unzip it to get `app-debug.apk`.
5. Copy that file to your phone and tap it to install (allow "install from
   unknown sources").

The recipe that does this lives in `.github/workflows/build-apk.yml`.

## Ideas you could add next

- Remember a default email so "Send to email" skips straight to it.
- Auto-upload to your own Google Drive.
- Transcribe each recording to text.
