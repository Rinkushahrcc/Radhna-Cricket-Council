# RCC OTP Worker (Cloudflare)

This Worker is the server-side bridge between RCC Android, MiniMoth OTP, Firebase Auth custom tokens, and a Firestore phone-to-UID mapping.

## Required Worker secrets / variables

Set these in Cloudflare Worker → Settings → Variables and Secrets:

- Secret `MINIMOTH_API_KEY`: the **live** MiniMoth API key (test key for sandbox testing only).
- Secret `FIREBASE_SERVICE_ACCOUNT_JSON`: the entire Firebase Admin SDK service-account JSON file contents. Never commit this value or send it in chat.
- Variable `FIREBASE_PROJECT_ID`: `rakhna-cricket-council`.
- Variable `FIREBASE_WEB_API_KEY`: Firebase Web API key from the app's google-services.json. This is a client identifier, not an Admin credential.
- Variable `ALLOWED_ORIGIN`: optional. For Android native requests, leave unset; the Worker returns permissive CORS headers.

The service account needs permission to read/write Firestore documents in the default database and mint Firebase custom tokens. Enable the Firestore API and Identity Toolkit API in the Google Cloud project if they are not already enabled.

## Endpoints

- `POST /auth/send` body: `{"phone":"+919876543210"}`
- `POST /auth/verify` body: `{"phone":"+919876543210","code":"123456"}`
- Existing signed-in email user linking: include the current Firebase ID token in verify:
  `{"phone":"+919876543210","code":"123456","firebaseIdToken":"<current Firebase ID token>"}`

A successful verify returns a Firebase custom token and UID. The Android client must call Firebase `signInWithCustomToken(customToken)`.

## UID continuity and safety

- Existing email accounts are linked only when the client supplies a valid Firebase ID token for that account. The Worker checks that an email account is verified before recording the phone mapping.
- Phone-only first-time users receive a stable UID derived from the normalized +91 phone number.
- A phone number already mapped to a different UID cannot be linked to a second account.
- Phone mappings are stored in Firestore at `phoneLinks/{sha256(normalizedPhone)}`; raw phone numbers are stored as document data, not as document IDs.
- MiniMoth verifies OTP; its session tokens are intentionally not used as Firebase sessions.
- This initial Worker does not update Firebase Auth's native `phoneNumber` property. RCC should display the verified phone from the user's Firestore profile / mapping. The Android integration must update `users/{uid}.phoneNumber` after Firebase sign-in.

## Important before production

This Worker is an initial backend implementation, not yet deployed or connected to the Android app. Do not deploy until secrets are configured and the app integration is committed and reviewed. Test with MiniMoth test key first; a test key does not send real SMS. Switch to the live key only after explicit approval because MiniMoth charges when an OTP is dispatched.

The app must not expose either secret. Never put the service-account JSON or MiniMoth API key in Android resources, source code, or the APK.


## RCC app data features added

- The Android app writes a minimal `publicProfiles/{uid}` directory record (display name and R2 photo key only) so signed-in RCC players can find one another for chat. Private email and phone data remain in `users/{uid}`.
- Text and image chat messages are stored under `chats/{chatId}/messages`. Voice messages and audio/video calling are not part of this feature.
- User blocks are stored under `users/{uid}/blocked/{otherUid}`; reports are written to `reports` and are readable by admins.
- Profile and chat images are stored privately in the Cloudflare R2 bucket using keys under `profilePhotos/{uid}/` and `chatPhotos/{chatId}/{senderUid}/`. Chat-photo deletion is restricted to the uploader; chat-photo reads require chat membership.

## Firebase rules deployment

Publish the repository's `firestore.rules` to the project's Firestore Rules page. Photo upload/download/delete now runs through the authenticated Cloudflare Worker and its private R2 binding; Firebase Storage is not used, so do not enable Firebase Blaze just for photos.

Existing accounts are added to the minimal public player directory when they next open the updated app while signed in. New accounts are added after registration.


## QR match confirmation and notifications (current app stage)

- Captains can create a short-lived, one-use QR invite containing a reference to a Firestore `matchInvites` document. The invite stores the selected teams, their saved Playing XI lists, and match type.
- The opposing captain scans the QR, reviews both team lists, and confirms. The creating captain's QR screen then enables Start Match. Firestore Rules require the confirmer to be a different signed-in account, require the invite to still be pending and unexpired, and prevent edits to the teams, Playing XI, and overs after creation.
- The invite is assigned to the opposing captain using their RCC Account ID shown under My Account; the creating captain enters this ID in the QR setup form, and only that account can confirm it. Once the creator finalizes the scorecard, the app calls the Worker `/match/verify` endpoint. The Worker checks the confirmed one-time invite, both captain identities, scorecard owner, match type, and finalized state before promoting the scorecard to `OFFICIAL` and writing a `QR_VERIFY` audit entry. Matches without a confirmed invite remain unverified.
- Firebase Cloud Messaging now registers device tokens, receives/displays notifications, and the Worker can send a chat push after a text or photo message is saved. The Firebase service account must have permission to send FCM messages, and the Firebase Cloud Messaging API must be enabled.
- Android 13+ asks the user for notification permission. Users can deny it; the app must not bypass that choice.


## Cloudflare R2 media setup (no Firebase Storage)

The Worker now expects an R2 bucket binding named `RCC_MEDIA`, configured in `wrangler.toml` with bucket name `rcc-media`. In Cloudflare Dashboard, create an R2 bucket named exactly `rcc-media`, then deploy the Worker with the R2 binding. The Worker accepts authenticated Firebase ID tokens for media upload, read, delete, chat push notification, and QR scorecard verification. Images are limited to 5 MB and are not exposed through public bucket URLs.

Cloudflare's published R2 Standard free allowance currently includes 10 GB-month storage, 1 million Class A operations, and 10 million Class B operations per month; usage above included amounts is billed. Review current account billing and pricing before enabling paid usage. This setup does not enable Firebase Blaze or UPI AutoPay.


### Cloudflare R2 and FCM activation checklist

1. In Cloudflare, create an R2 bucket named exactly `rcc-media`. Keep public access disabled.
2. Deploy `cloudflare/worker.js` using the `RCC_MEDIA` binding in `cloudflare/wrangler.toml`.
3. Keep the existing Worker secrets `MINIMOTH_API_KEY` and `FIREBASE_SERVICE_ACCOUNT_JSON` configured; keep `FIREBASE_PROJECT_ID` and `FIREBASE_WEB_API_KEY` as Worker variables.
4. Enable the Firebase Cloud Messaging API for the Google Cloud project and ensure the service account has permission to send FCM messages.
5. Add the deployed Worker base URL to the GitHub Actions secret `RCC_OTP_API_URL` before the next Android build.
6. Publish `firestore.rules` in Firebase Console. No Firebase Storage bucket or Firebase Blaze upgrade is required by this R2 implementation.

Do not paste API keys or service-account JSON into chat, source files, or screenshots. Do not enable billing or AutoPay without reviewing the account's pricing and explicitly choosing to do so.

### Latest security hardening

- Chat threads must contain two distinct signed-in participant UIDs; participants cannot be changed after creation, and thread updates are limited to the timestamp field.
- Chat messages are immutable after creation and accept only text/image fields. Firestore Rules reject audio/video message payload fields.
- Player reports cannot be self-reports and accept only reporter, reported player, reason, and creation timestamp fields.
- QR verification checks that the assigned captain confirmed before the invite expiry. Promotion to Official and its audit record are committed together, so one cannot succeed without the other.

## First Super Admin setup

Before using finalized-scorecard protection in production, create the first admin document from the Firebase Console using an authorized project owner account:

1. Open Firestore Database → Data.
2. Create collection `admins` if it does not exist.
3. Create a document whose document ID is the Super Admin's Firebase Authentication UID (shown in RCC → My Account → Account ID).
4. Add the string field `role` with value `super_admin`.

The Android app does not let a normal user assign themselves an admin role. Firestore Rules deny client writes to `admins`; use Firebase Console / trusted Admin SDK only. To add another admin, create `admins/{that-user-uid}` with `role: admin` after verifying their identity. Never share Firebase service-account credentials.
