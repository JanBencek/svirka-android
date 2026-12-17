# Svirka on the App Store

The iOS app is ready to build. CI (`.forgejo/workflows/ios.yml`, on the MacBook runner) makes an unsigned build now.
After you join the Apple Developer Program, do the steps below once. Then each run of the workflow sends a new build
to App Store Connect.

## What makes the app acceptable for review

- The app contains no music. The user types the address of a server (Navidrome or Subsonic) and logs in. On iOS the
  server field starts empty (`defaultServerUrl` in `PlatformContext.ios.kt`). Android keeps music.bencit.com.
- There is no sign-up and no in-app purchase in the app. Thus Apple does not require account deletion or payments.
- The app does not update itself on iOS (the update check is for Android only).
- On iOS, the Import tab is "Upload": it only sends audio files that the user selects in the Files app to the server
  (`linkImport` in `PlatformContext.ios.kt`). The search and the link import (YouTube, Spotify and other services) are
  for Android only. Apple rejects apps that download music from such services (Guideline 5.2.3). Do not hide the
  search only from the reviewer: a hidden feature (Guideline 2.3.1) can close the developer account.
- On a plain Navidrome, the app hides the Svirka-only parts (Friends, Import, Send feedback, Change password). It
  shows them after it connects to a Svirka server (`ConnectManager.svirkaServer`).
- The app is for iPhone only (`TARGETED_DEVICE_FAMILY = 1`). It also runs on iPad, in the iPhone size.

## 1. Join the program (once)

1. Enroll at https://developer.apple.com/programs/enroll/ (99 USD each year).
   - As an individual, the App Store shows your own name as the seller.
   - As an organization (BencIT), you need a D-U-N-S number. Apple then shows the company name.
2. Go to https://developer.apple.com/account → Membership. Write down the Team ID (10 characters).

## 2. Register the app (once)

1. Go to developer.apple.com → Certificates, IDs & Profiles → Identifiers → "+" → App IDs → App.
   - Description: `Svirka`. Bundle ID (Explicit): `com.bencit.svirka`. Select no capabilities.
2. Go to https://appstoreconnect.apple.com → Apps → "+" → New App.
   - Platform: iOS. Name: `Svirka` (if another app has this name, use `Svirka Music`).
   - Primary language: English (U.K.). Bundle ID: `com.bencit.svirka`. SKU: `svirka-ios`. User access: Full Access.

## 3. Give CI access (once)

1. App Store Connect → Users and Access → Integrations → App Store Connect API → Team Keys → "+".
   - Name: `Forgejo CI`. Access: **Admin** (CI then can make the distribution certificate in the cloud).
2. Download the `AuthKey_<KEY ID>.p8` file. Apple lets you download it only one time.
3. Go to https://git.bencit.com/jan/svirka-android/settings/actions/secrets and add these secrets:

   | Secret | Value |
   |---|---|
   | `APPLE_TEAM_ID` | The Team ID from step 1 |
   | `ASC_KEY_ID` | The Key ID of the new key |
   | `ASC_ISSUER_ID` | The Issuer ID (above the list of keys) |
   | `ASC_KEY_P8` | All the text in the `.p8` file |

## 4. Send a build

1. Make sure that the MacBook is on, and that Xcode (not only the Command Line Tools) is installed on it.
2. Start the workflow: Actions → iOS → Run workflow (branch master). Or push a tag: `git tag ios-v1.0.0 && git push --tags`.
3. After about 10–30 minutes, the build shows in App Store Connect → TestFlight.
4. The build number is the run number. For a new App Store version, increase `NAVIC_PROJECT_VERSION` in
   `Configuration/Config.xcconfig`.

If the first signed run fails at signing, open the project one time in Xcode on the MacBook. Log in to the Apple
account (Xcode → Settings → Accounts), then run the workflow again.

## 5. TestFlight (for a small group, before or without the App Store)

- Internal testers: up to 100 people that you add in App Store Connect → Users and Access. No review.
- External testers: up to 10,000 people with a public link. The first build of each version gets a short beta review.
- Each TestFlight build stops after 90 days.

## 6. The App Store listing

**Subtitle** (30 characters maximum): `Player for your music server`

**Promotional text:** `Play the music on your own Navidrome or Subsonic server, with lyrics, playlists and downloads.`

**Description:**

```
Svirka is a music player for your own music server. It works with Navidrome and other servers that use the Subsonic API.

Svirka contains no music. Type the address of your server and log in with your account on that server. Svirka then plays the music that is on the server.

- Browse your library by album, artist, genre and playlist
- Search the whole library
- Synced lyrics
- Download songs and albums to play them offline
- Background playback, lock screen and Control Center controls
- Likes, playlists and play counts, kept on your server
- Internet radio stations from your server
- Upload songs that you own from the Files app to your server

On a Svirka server, you can also listen together with friends (Jam), see what your friends play, and control playback on your other devices.
```

**Keywords** (100 characters maximum): `navidrome,subsonic,music server,self-hosted,music player,opensubsonic,lyrics,offline,streaming`

**Category:** Music. **Secondary category:** Entertainment.

**Privacy Policy URL** and **Support URL:** `https://music.bencit.com/privacy`

**Copyright:** `2026 BencIT` (or your name, if you enroll as an individual)

**Age rating:** answer "None" to all questions, except "Profanity or Crude Humor": "Infrequent/Mild" (the songs on a
server can have such lyrics). "Unrestricted Web Access": No.

## 7. App Privacy (App Store Connect → App Privacy)

The app sends data only to the server that the user types, and song names to public lyrics services. For users of
music.bencit.com, BencIT operates that server. Thus answer "Yes, we collect data" with these types. For each type:
"Linked to the user: Yes", "Used for tracking: No", purpose "App Functionality".

- Contact Info: none.
- Identifiers → User ID (the username).
- Usage Data → Product Interaction (what you play, likes, Jam).
- Diagnostics → Other Diagnostic Data (error reports when playback fails).
- User Content → Other User Content (feedback, playlists).

## 8. Notes for App Review

Make an account for the reviewer. Do not give the reviewer your own library. Apple can reject the app if the review
account plays commercial music that you have no licence for (Guideline 5.2). Use one of these:

- **Recommended:** On music.bencit.com, make a second Navidrome library with only free music (for example Creative
  Commons albums from the Free Music Archive). Make a user `appreview` that can see only that library. Then the
  reviewer can also test Friends and Jam.
- Or use Navidrome's public demo server: `https://demo.navidrome.org`, user `demo`, password `demo`. Its music is
  Creative Commons. On this server, the Svirka-only parts do not show.

Before you give the account to Apple: the import bot saves each upload in the main library (`MUSIC_DIR` in
`~/services/music/bot/bot.py`). The review account sees only its own library, so its uploads would seem to fail.
Make the bot save uploads from the review accounts in the review folder.

Text for "Notes" (App Review Information):

```
Svirka is a client for self-hosted music servers (Navidrome / Subsonic API). The app contains no music and no content of its own: the user types the address of their own server and logs in with their account on that server.

To test, enter these values on the first screen:
Server: <server address>
Username: <user>
Password: <password>

The music on this test account is licensed under Creative Commons. The Upload tab sends audio files that the user owns, selected in the Files app, to the user's server.

NSAllowsArbitraryLoads is set because users often run their server at home, on a local address or with a self-signed certificate (for example http://192.168.1.10:4533). The app connects only to the server that the user types.
```

Use the same values in "Sign-in required" → User name / Password.

## 9. Screenshots

Apple needs screenshots for the 6.9-inch iPhone (1320 × 2868 or 1290 × 2796 pixels), 3 to 10 images.

- On the MacBook: Xcode → Open Developer Tool → Simulator → iPhone 16 Pro Max. Run the app there and press Cmd+S for each
  screenshot.
- Use the review account with free music. Do not show covers of commercial albums: Apple can reject screenshots with
  content that you have no rights to.
- Good screens: Library, an album, the full player, lyrics, search.
