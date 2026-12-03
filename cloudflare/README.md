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
