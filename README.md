# Lumen

Lumen is a native Android event management app for private and semi-public events. Hosts create events, approve guests, share event photos and playlists, and check guests in with QR codes. Guests join with a short invite code and get a shared event workspace.

The app is built with Kotlin, Jetpack Compose, Hilt, Firebase Auth, Cloud Firestore, and Firebase Storage. There is no custom backend server yet; Firebase security rules are the backend authorization boundary.

## What It Solves

- Hosts can manage event details, guest approval, media sharing, playlists, and QR check-in from one app.
- Guests can join with a 6-character invite code instead of needing a deep link.
- Event data updates in realtime through Firestore listeners.
- Firebase rules now enforce the important backend permissions instead of relying only on UI checks.

## Core Features

- Google sign-in and user profiles
- Event creation with date, location, background image, capacity, and visibility settings
- Invite-code based join flow with pending approval
- Guest list, pending approvals, and guest detail screens
- QR code display for guests and QR scanner check-in for hosts
- Shared event photo gallery backed by Firebase Storage
- Shared YouTube playlist links
- Material 3 Compose UI with dark theme support

## Current Architecture

```text
app/src/main/java/com/eventapp/lumen/
├── data/
│   ├── model/          Firestore DTOs used by the app
│   └── repository/     Firebase access and business operations
├── di/                 Hilt providers for Firebase and app dependencies
├── ui/
│   ├── components/     Reusable Compose components
│   ├── navigation/     Navigation routes and graph
│   ├── screens/        Feature screens and ViewModels
│   └── theme/          Color, type, spacing, animation tokens
└── util/               Result wrapper, formatting, image compression, invite codes
```

Flow:

```text
Compose Screen
  -> ViewModel
  -> Repository
  -> Firebase Auth / Firestore / Storage
  -> StateFlow back to UI
```

Patterns currently used:

- MVVM with Compose
- Repository pattern
- Hilt dependency injection
- StateFlow for UI state
- Firestore snapshot listeners wrapped with Flow
- Firebase emulator tests for backend authorization rules

Patterns still missing for production scale:

- Use-case/interactor layer for complex workflows
- Repository interfaces and fake repositories for JVM tests
- Membership subcollections instead of event-level member arrays
- Cloud Functions for privileged mutations
- WorkManager for background uploads
- Room cache for offline event and QR display

## Firebase Schema

```text
/users/{userId}
  userId, email, displayName, photoUrl, bio, social handles, createdAt

/events/{eventId}
  eventId, hostId, name, description, date, location, latitude, longitude
  durationMinutes, backgroundImageUrl, inviteCode
  guestIds[], pendingGuestIds[], photoCount, playlistUrls[]
  musicPlaylistUrl, sharedAlbumUrl, maxGuests
  isPublic, isCancelled, showPhotosToGuests, showPlaylistsToGuests
  createdAt, updatedAt

/pending_guests/{eventId}_{userId}
  pendingGuestId, eventId, userId, userName, userEmail, userPhotoUrl, requestedAt

/invitations/{eventId}_{userId}
  invitationId, eventId, userId, userName, userEmail, userPhotoUrl
  status, qrToken, checkedIn, checkedInAt, createdAt

/photos/{photoId}
  photoId, eventId, userId, userName, userPhotoUrl
  imageUrl, thumbnailUrl, uploadedAt

Storage:
/events/{eventId}/{photoId}.jpg
/profile_images/{userId}/{timestamp}.jpg
```

Guest workflow consistency:

- Join requests update `events.pendingGuestIds` and create `pending_guests/{eventId}_{userId}` in one atomic Firestore batch.
- Host approval updates `events.guestIds`, removes `events.pendingGuestIds`, creates `invitations/{eventId}_{userId}`, and deletes the pending document in one Firestore transaction.
- Host rejection removes the pending array entry and deterministic pending document in one Firestore transaction.

Important trade-off: `guestIds` and `pendingGuestIds` are still stored on the event document for compatibility with the current UI and queries. Atomic writes reduce split-write drift, but large events should migrate membership to documents such as `events/{eventId}/members/{userId}`.

## Backend Rules

The Firebase CLI deploys:

- `firestore.rules`
- `storage.rules`
- `firestore.indexes.json`

`firestore.rules.production` is a mirrored copy of `firestore.rules` for manual Firebase Console copy-paste if needed.

Rules currently enforce:

- Users can write only their own profile.
- Private events are readable by host, approved guests, and pending guests.
- Guests cannot edit host-only event fields.
- Guests can create one pending join request.
- Hosts create invitations and perform QR check-in.
- Photo metadata is readable only by event members.
- Event image uploads require event membership, image content type, and file size limits.
- Profile image uploads require the matching user ID.
- Join requests and invitation creation validate post-transaction state with `getAfter()` so related documents are committed together.

Known rule compromise:

- Invite-code lookup currently allows a signed-in user to run a limited single-result event query. Replace this with a Cloud Function or dedicated `inviteCodes/{codeHash}` document before public discovery or large-scale use.

Indexes:

- Keep composite indexes for `events.hostId + date`, `events.guestIds array-contains + date`, and `photos.eventId + uploadedAt`.
- Equality-only invitation and pending-guest lookups use deterministic document IDs first, with legacy equality-query fallbacks. They do not need committed composite indexes unless production telemetry shows query latency worth optimizing.
- `events.inviteCode` uses Firestore's automatic single-field index; no explicit field override is needed.

## Setup

Prerequisites:

- Android Studio
- JDK 17 or newer
- Firebase project
- Android device or emulator
- Node.js for Firebase rules tests

Firebase setup:

1. Create a Firebase project.
2. Add Android app package `com.eventapp.lumen`.
3. Download `google-services.json` into `app/`.
4. Enable Google sign-in in Firebase Authentication.
5. Create the default Cloud Firestore database.
6. Enable Firebase Storage.
7. Add SHA-1/SHA-256 fingerprints for Google sign-in.
8. Add your Maps key to ignored local config: `MAPS_API_KEY=your_key_here` in `local.properties`, or export `MAPS_API_KEY` in CI.

`app/google-services.json.example` is intentionally kept as a placeholder template. The real `app/google-services.json` is local config and must be regenerated for `com.eventapp.lumen`; the old `com.eventapp.intraview` Firebase Android app registration will not match this package.

Restrict the Maps API key in Google Cloud Console to Android package `com.eventapp.lumen` and the app SHA-1 certificate fingerprint. Do not commit real API keys.

Build:

```bash
./gradlew assembleDebug
```

Run from Android Studio after Gradle sync.

## Firebase Deployment

Deploy rules and indexes:

```bash
npm install
npx firebase-tools deploy --only firestore:rules,firestore:indexes,storage
```

Run the local rule suite first:

```bash
npm run test:rules
```

The test suite starts the Firestore and Storage emulators and verifies private event access, invite-code lookup, guest write restrictions, deterministic pending/invitation IDs, host QR check-in, photo access, and Storage image authorization.

## Verification

```bash
npm run test:rules
./gradlew assembleDebug
```

Manual smoke test:

- Sign in with Google.
- Create an event.
- Join from a second account with the invite code.
- Approve the pending guest.
- Confirm the guest receives a QR code.
- Scan the QR code as host.
- Upload and view a photo as an event member.
- Confirm unrelated users cannot open private event resources.

## Current Limits

- Network-first only; no offline-first cache.
- No background photo uploads.
- No generated thumbnails; `thumbnailUrl` currently uses the same URL as `imageUrl`.
- No push notifications.
- Event membership arrays limit large event scalability.
- Invite-code lookup still uses a limited client query.
- Most app logic still lives in ViewModels/repositories rather than use cases.
- No Android unit/UI test suite yet beyond Firebase rule tests.

## Recommended Next Steps

Phase 1: production security hardening

- Enable Firebase App Check.
- Move Google Maps and OAuth client configuration out of source files.
- Add Firebase budget and usage alerts.
- Add CI for `npm run test:rules` and `./gradlew assembleDebug`.

Phase 2: backend mutation migration

- Add Cloud Functions for join requests, approval/rejection, QR check-in, photo counters, invite lookup, and thumbnail generation.
- Replace `guestIds` and `pendingGuestIds` arrays with membership documents.
- Add cursor pagination for guests, photos, playlists, and public event discovery.

Phase 3: mobile architecture cleanup

- Add use cases for `JoinEvent`, `ApproveGuest`, `CheckInGuest`, `UploadPhoto`, and `UpdateEventSettings`.
- Add repository interfaces and fake implementations.
- Add WorkManager for background uploads.
- Add Room for offline QR/event display.
- Add Crashlytics and Performance Monitoring.

## Repository Hygiene

The README is the single source of truth for setup, architecture, schema, security, and verification.

Historical change logs, one-off bug-fix markdown files, source dumps, generated diagram exports, and dated setup notes should not be treated as canonical documentation. Keep source diagrams only when they are actively maintained.

Useful files to keep:

- `README.md`
- `firestore.rules`
- `firestore.rules.production`
- `storage.rules`
- `firestore.indexes.json`
- `firebase.json`
- `package.json`
- `app/google-services.json.example`
- `test/security-rules.test.mjs`
- current source code under `app/`
- optional maintained PlantUML sources under `diagrams/`
