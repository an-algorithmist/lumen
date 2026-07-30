import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { after, before, beforeEach, describe, it } from "node:test";
import {
  assertFails,
  assertSucceeds,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  collection,
  deleteDoc,
  doc,
  getDoc,
  getDocs,
  limit,
  query,
  runTransaction,
  setDoc,
  Timestamp,
  updateDoc,
  where,
  writeBatch,
} from "firebase/firestore";
import {
  deleteObject,
  getBytes,
  ref,
  uploadBytes,
} from "firebase/storage";

const PROJECT_ID = "lumen-f6699";

let testEnv;

const now = Timestamp.fromDate(new Date("2026-07-04T00:00:00Z"));

function userDoc(id, overrides = {}) {
  return {
    userId: id,
    email: `${id}@example.com`,
    displayName: id,
    photoUrl: "",
    createdAt: now,
    ...overrides,
  };
}

function eventDoc(overrides = {}) {
  return {
    eventId: "event1",
    hostId: "host",
    name: "Launch Party",
    description: "",
    date: now,
    location: "Venue",
    latitude: null,
    longitude: null,
    durationMinutes: 120,
    backgroundImageUrl: "https://example.com/bg.jpg",
    inviteCode: "ABC123",
    guestIds: ["guest"],
    pendingGuestIds: [],
    photoCount: 0,
    playlistUrls: [],
    musicPlaylistUrl: null,
    sharedAlbumUrl: null,
    maxGuests: 10,
    isPublic: false,
    isCancelled: false,
    showPhotosToGuests: true,
    showPlaylistsToGuests: true,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function invitationDoc(overrides = {}) {
  return {
    invitationId: "invite1",
    eventId: "event1",
    userId: "guest",
    userName: "Guest",
    userEmail: "guest@example.com",
    userPhotoUrl: "",
    status: "PENDING",
    qrToken: "00000000-0000-4000-8000-000000000000",
    checkedIn: false,
    checkedInAt: null,
    createdAt: now,
    ...overrides,
  };
}

function photoDoc(overrides = {}) {
  return {
    photoId: "photo1",
    eventId: "event1",
    userId: "guest",
    userName: "Guest",
    userPhotoUrl: "",
    imageUrl: "gs://bucket/events/event1/photo1.jpg",
    thumbnailUrl: "gs://bucket/events/event1/photo1.jpg",
    uploadedAt: now,
    ...overrides,
  };
}

async function seedBaseData() {
  await testEnv.withSecurityRulesDisabled(async (context) => {
    const db = context.firestore();
    await setDoc(doc(db, "users/host"), userDoc("host"));
    await setDoc(doc(db, "users/guest"), userDoc("guest"));
    await setDoc(doc(db, "users/other"), userDoc("other"));
    await setDoc(doc(db, "events/event1"), eventDoc());
    await setDoc(doc(db, "invitations/invite1"), invitationDoc());
    await setDoc(doc(db, "photos/photo1"), photoDoc());
  });
}

before(async () => {
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules: readFileSync("firestore.rules", "utf8"),
    },
    storage: {
      rules: readFileSync("storage.rules", "utf8"),
    },
  });
});

beforeEach(async () => {
  await testEnv.clearFirestore();
  await testEnv.clearStorage();
  await seedBaseData();
});

after(async () => {
  await testEnv.cleanup();
});

describe("Firestore security rules", () => {
  it("blocks unauthenticated access", async () => {
    const db = testEnv.unauthenticatedContext().firestore();
    await assertFails(getDoc(doc(db, "events/event1")));
  });

  it("allows members to read a private event and blocks unrelated users", async () => {
    const guestDb = testEnv.authenticatedContext("guest").firestore();
    const otherDb = testEnv.authenticatedContext("other").firestore();

    await assertSucceeds(getDoc(doc(guestDb, "events/event1")));
    await assertFails(getDoc(doc(otherDb, "events/event1")));
  });

  it("allows limited invite-code lookup for joining", async () => {
    const db = testEnv.authenticatedContext("other").firestore();
    const inviteLookup = query(
      collection(db, "events"),
      where("inviteCode", "==", "ABC123"),
      limit(1),
    );

    await assertSucceeds(getDocs(inviteLookup));
  });

  it("prevents guests from editing host-only event settings", async () => {
    const db = testEnv.authenticatedContext("guest").firestore();
    await assertFails(updateDoc(doc(db, "events/event1"), {
      maxGuests: 500,
    }));
  });

  it("allows guests to add collaborative playlists only when enabled", async () => {
    const db = testEnv.authenticatedContext("guest").firestore();
    await assertSucceeds(updateDoc(doc(db, "events/event1"), {
      playlistUrls: ["https://youtube.com/playlist?list=abc"],
    }));

    await testEnv.withSecurityRulesDisabled(async (context) => {
      await updateDoc(doc(context.firestore(), "events/event1"), {
        showPlaylistsToGuests: false,
        playlistUrls: [],
      });
    });

    await assertFails(updateDoc(doc(db, "events/event1"), {
      playlistUrls: ["https://youtube.com/playlist?list=abc"],
    }));
  });

  it("requires pending guest document IDs to match stored IDs", async () => {
    const db = testEnv.authenticatedContext("other").firestore();

    await testEnv.withSecurityRulesDisabled(async (context) => {
      await updateDoc(doc(context.firestore(), "events/event1"), {
        pendingGuestIds: ["other"],
      });
    });

    await assertFails(setDoc(doc(db, "pending_guests/wrong_id"), {
      pendingGuestId: "event1_other",
      eventId: "event1",
      userId: "other",
      userName: "Other",
      userEmail: "other@example.com",
      userPhotoUrl: "",
      requestedAt: now,
    }));

    await assertSucceeds(setDoc(doc(db, "pending_guests/event1_other"), {
      pendingGuestId: "event1_other",
      eventId: "event1",
      userId: "other",
      userName: "Other",
      userEmail: "other@example.com",
      userPhotoUrl: "",
      requestedAt: now,
    }));
  });

  it("requires self join requests to create the pending guest document atomically", async () => {
    const db = testEnv.authenticatedContext("other").firestore();

    await assertFails(updateDoc(doc(db, "events/event1"), {
      pendingGuestIds: ["other"],
      updatedAt: now,
    }));

    const batch = writeBatch(db);
    batch.update(doc(db, "events/event1"), {
      pendingGuestIds: ["other"],
      updatedAt: now,
    });
    batch.set(doc(db, "pending_guests/event1_other"), {
      pendingGuestId: "event1_other",
      eventId: "event1",
      userId: "other",
      userName: "Other",
      userEmail: "other@example.com",
      userPhotoUrl: "",
      requestedAt: now,
    });

    await assertSucceeds(batch.commit());
  });

  it("allows hosts to approve pending guests atomically", async () => {
    const db = testEnv.authenticatedContext("host").firestore();

    await testEnv.withSecurityRulesDisabled(async (context) => {
      const adminDb = context.firestore();
      await updateDoc(doc(adminDb, "events/event1"), {
        pendingGuestIds: ["other"],
      });
      await setDoc(doc(adminDb, "pending_guests/event1_other"), {
        pendingGuestId: "event1_other",
        eventId: "event1",
        userId: "other",
        userName: "Other",
        userEmail: "other@example.com",
        userPhotoUrl: "",
        requestedAt: now,
      });
    });

    await assertSucceeds(runTransaction(db, async (transaction) => {
      const eventRef = doc(db, "events/event1");
      const pendingGuestRef = doc(db, "pending_guests/event1_other");
      const invitationRef = doc(db, "invitations/event1_other");
      const eventSnapshot = await transaction.get(eventRef);
      const event = eventSnapshot.data();

      transaction.update(eventRef, {
        guestIds: [...event.guestIds, "other"],
        pendingGuestIds: event.pendingGuestIds.filter((userId) => userId !== "other"),
        updatedAt: now,
      });
      transaction.set(invitationRef, invitationDoc({
        invitationId: "event1_other",
        userId: "other",
        userName: "Other",
        userEmail: "other@example.com",
      }));
      transaction.delete(pendingGuestRef);
    }));
  });

  it("requires invitation document IDs to match stored IDs", async () => {
    const db = testEnv.authenticatedContext("host").firestore();

    await assertFails(setDoc(doc(db, "invitations/wrong_id"), {
      ...invitationDoc({ invitationId: "event1_guest" }),
    }));

    await assertSucceeds(setDoc(doc(db, "invitations/event1_guest"), {
      ...invitationDoc({ invitationId: "event1_guest" }),
    }));
  });

  it("allows hosts to check guests in and blocks guests from self check-in", async () => {
    const hostDb = testEnv.authenticatedContext("host").firestore();
    const guestDb = testEnv.authenticatedContext("guest").firestore();

    await assertFails(updateDoc(doc(guestDb, "invitations/invite1"), {
      checkedIn: true,
      checkedInAt: now,
    }));

    await assertSucceeds(updateDoc(doc(hostDb, "invitations/invite1"), {
      checkedIn: true,
      checkedInAt: now,
    }));
  });

  it("allows only event members to read photos", async () => {
    const guestDb = testEnv.authenticatedContext("guest").firestore();
    const otherDb = testEnv.authenticatedContext("other").firestore();

    await assertSucceeds(getDoc(doc(guestDb, "photos/photo1")));
    await assertFails(getDoc(doc(otherDb, "photos/photo1")));
  });

  it("allows photo deletion by owner or host only", async () => {
    const guestDb = testEnv.authenticatedContext("guest").firestore();
    const otherDb = testEnv.authenticatedContext("other").firestore();

    await assertFails(deleteDoc(doc(otherDb, "photos/photo1")));
    await assertSucceeds(deleteDoc(doc(guestDb, "photos/photo1")));
  });
});

describe("Storage security rules", () => {
  it("allows event image uploads by members and blocks unrelated users", async () => {
    const guestStorage = testEnv.authenticatedContext("guest").storage();
    const otherStorage = testEnv.authenticatedContext("other").storage();
    const bytes = new Uint8Array([1, 2, 3]);

    await assertSucceeds(uploadBytes(
      ref(guestStorage, "events/event1/photo2.jpg"),
      bytes,
      { contentType: "image/jpeg" },
    ));

    await assertFails(uploadBytes(
      ref(otherStorage, "events/event1/photo3.jpg"),
      bytes,
      { contentType: "image/jpeg" },
    ));
  });

  it("rejects non-image uploads", async () => {
    const guestStorage = testEnv.authenticatedContext("guest").storage();
    await assertFails(uploadBytes(
      ref(guestStorage, "events/event1/not-image.txt"),
      new Uint8Array([1, 2, 3]),
      { contentType: "text/plain" },
    ));
  });

  it("allows only hosts to delete event files", async () => {
    const hostStorage = testEnv.authenticatedContext("host").storage();
    const guestStorage = testEnv.authenticatedContext("guest").storage();

    await testEnv.withSecurityRulesDisabled(async (context) => {
      await uploadBytes(
        ref(context.storage(), "events/event1/photo1.jpg"),
        new Uint8Array([1, 2, 3]),
        { contentType: "image/jpeg" },
      );
    });

    await assertSucceeds(getBytes(ref(guestStorage, "events/event1/photo1.jpg")));
    await assertFails(deleteObject(ref(guestStorage, "events/event1/photo1.jpg")));
    await assertSucceeds(deleteObject(ref(hostStorage, "events/event1/photo1.jpg")));
  });
});

assert.ok(testEnv === undefined || testEnv);
