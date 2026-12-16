const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const ALICE_EMAIL = "alice@wapp.gh";
const BOB_UID = "bob_uid_456";
const BOB_EMAIL = "bob@wapp.gh";
const UNVERIFIED_UID = "unverified_789";
const UNVERIFIED_EMAIL = "bob@wapp.gh";
const BIZ_ID = "biz_mtn_accra_1";
const INVITE_ID = "invite_bob_1";

const DEFAULT_PERMS = {
  canRunTransactions: true,
  canEditCustomUssd: false,
  canViewHistory: true,
  canManageSettings: false,
};

const ADMIN_PERMS = {
  canRunTransactions: true,
  canEditCustomUssd: true,
  canViewHistory: true,
  canManageSettings: true,
};

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function verifiedCtx(uid, email) {
  return testEnv
    .authenticatedContext(uid, { email, email_verified: true })
    .firestore();
}

function unverifiedCtx(uid, email) {
  return testEnv
    .authenticatedContext(uid, { email, email_verified: false })
    .firestore();
}

test("Unauthenticated user: denied across all Phase 3 collections", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  const past = new Date(Date.now() - 2000);

  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(unauthDb.collection("businesses").doc(BIZ_ID).get());
  await assertFails(unauthDb.collection("invites").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).set({
      uid: ALICE_UID,
      email: ALICE_EMAIL,
      fullName: "Alice",
      emailVerified: true,
      createdAt: past,
      updatedAt: past,
    })
  );
});

test("User profile: owner CRUD, no role field allowed, no listing or cross-user read", async () => {
  const aliceDb = verifiedCtx(ALICE_UID, ALICE_EMAIL);
  const bobDb = verifiedCtx(BOB_UID, BOB_EMAIL);
  const past = new Date(Date.now() - 5000);

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      uid: ALICE_UID,
      email: ALICE_EMAIL,
      fullName: "Alice Mensah",
      emailVerified: true,
      createdAt: past,
      updatedAt: past,
    })
  );

  await assertSucceeds(aliceDb.collection("users").doc(ALICE_UID).get());

  // Cross-user read & listing denied (PII protection)
  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(aliceDb.collection("users").get());

  // Self-assigned role or ghost field denied
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      fullName: "Alice M.",
      role: "ADMIN",
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Valid display name + activeBusinessId update succeeds
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).update({
      fullName: "Alice M.",
      activeBusinessId: BIZ_ID,
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // Future timestamp rejected
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      fullName: "Future Hack",
      updatedAt: new Date(Date.now() + 60000),
    })
  );
});

test("Business creation batch: verified owner creates business, ADMIN member, and membership index", async () => {
  const aliceDb = verifiedCtx(ALICE_UID, ALICE_EMAIL);
  const past = new Date(Date.now() - 5000);

  const batch = aliceDb.batch();
  batch.set(aliceDb.collection("businesses").doc(BIZ_ID), {
    name: "Kofi MoMo Ventures",
    ownerUid: ALICE_UID,
    adminUids: [ALICE_UID],
    createdAt: past,
    updatedAt: past,
  });
  batch.set(
    aliceDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .doc(ALICE_UID),
    {
      businessId: BIZ_ID,
      uid: ALICE_UID,
      email: ALICE_EMAIL,
      displayName: "Alice Mensah",
      role: "ADMIN",
      permissions: ADMIN_PERMS,
      active: true,
      adminUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    }
  );
  batch.set(
    aliceDb
      .collection("users")
      .doc(ALICE_UID)
      .collection("memberships")
      .doc(BIZ_ID),
    {
      businessId: BIZ_ID,
      businessName: "Kofi MoMo Ventures",
      uid: ALICE_UID,
      role: "ADMIN",
      createdAt: past,
      updatedAt: past,
    }
  );

  await assertSucceeds(batch.commit());

  // Unverified user cannot create a business
  const unverifiedDb = unverifiedCtx(UNVERIFIED_UID, "u@wapp.gh");
  await assertFails(
    unverifiedDb.collection("businesses").doc("biz_unverified").set({
      name: "Unverified Biz",
      ownerUid: UNVERIFIED_UID,
      adminUids: [UNVERIFIED_UID],
      createdAt: past,
      updatedAt: past,
    })
  );
});

test("Invites & RBAC: Admin invites Operator; Operator accepts atomically; Operator cannot self-promote or edit permissions", async () => {
  const aliceDb = verifiedCtx(ALICE_UID, ALICE_EMAIL);
  const bobDb = verifiedCtx(BOB_UID, BOB_EMAIL);
  const past = new Date(Date.now() - 5000);

  // Setup business + Alice admin
  const setupBatch = aliceDb.batch();
  setupBatch.set(aliceDb.collection("businesses").doc(BIZ_ID), {
    name: "Accra Agent Hub",
    ownerUid: ALICE_UID,
    adminUids: [ALICE_UID],
    createdAt: past,
    updatedAt: past,
  });
  setupBatch.set(
    aliceDb.collection("businesses").doc(BIZ_ID).collection("members").doc(ALICE_UID),
    {
      businessId: BIZ_ID,
      uid: ALICE_UID,
      email: ALICE_EMAIL,
      displayName: "Alice",
      role: "ADMIN",
      permissions: ADMIN_PERMS,
      active: true,
      adminUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    }
  );
  await assertSucceeds(setupBatch.commit());

  // Admin creates invite for Bob
  await assertSucceeds(
    aliceDb.collection("invites").doc(INVITE_ID).set({
      businessId: BIZ_ID,
      businessName: "Accra Agent Hub",
      email: BOB_EMAIL,
      role: "OPERATOR",
      permissions: DEFAULT_PERMS,
      status: "PENDING",
      invitedByUid: ALICE_UID,
      adminUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    })
  );

  // Unverified Bob spoof email MUST be rejected from listing or accepting invite
  const spoofDb = unverifiedCtx(UNVERIFIED_UID, UNVERIFIED_EMAIL);
  await assertFails(
    spoofDb
      .collection("invites")
      .where("email", "==", UNVERIFIED_EMAIL)
      .where("status", "==", "PENDING")
      .get()
  );
  await assertFails(spoofDb.collection("invites").doc(INVITE_ID).get());

  // Verified Bob lists his pending invites (aligned with Repository query)
  await assertSucceeds(
    bobDb
      .collection("invites")
      .where("email", "==", BOB_EMAIL)
      .where("status", "==", "PENDING")
      .get()
  );

  // Unfiltered invites query fails
  await assertFails(bobDb.collection("invites").get());

  // Bob CANNOT forge ADMIN role when accepting invite
  const badAccept = bobDb.batch();
  badAccept.update(bobDb.collection("invites").doc(INVITE_ID), {
    status: "ACCEPTED",
    acceptedByUid: BOB_UID,
    updatedAt: new Date(Date.now() - 1000),
  });
  badAccept.set(
    bobDb.collection("businesses").doc(BIZ_ID).collection("members").doc(BOB_UID),
    {
      businessId: BIZ_ID,
      uid: BOB_UID,
      email: BOB_EMAIL,
      displayName: "Bob",
      role: "ADMIN",
      permissions: ADMIN_PERMS,
      active: true,
      adminUids: [ALICE_UID],
      inviteId: INVITE_ID,
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    }
  );
  await assertFails(badAccept.commit());

  // Bob accepts invite properly as OPERATOR with matching permissions
  const acceptBatch = bobDb.batch();
  acceptBatch.update(bobDb.collection("invites").doc(INVITE_ID), {
    status: "ACCEPTED",
    acceptedByUid: BOB_UID,
    updatedAt: new Date(Date.now() - 1000),
  });
  acceptBatch.set(
    bobDb.collection("businesses").doc(BIZ_ID).collection("members").doc(BOB_UID),
    {
      businessId: BIZ_ID,
      uid: BOB_UID,
      email: BOB_EMAIL,
      displayName: "Bob",
      role: "OPERATOR",
      permissions: DEFAULT_PERMS,
      active: true,
      adminUids: [ALICE_UID],
      inviteId: INVITE_ID,
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    }
  );
  acceptBatch.set(
    bobDb.collection("users").doc(BOB_UID).collection("memberships").doc(BIZ_ID),
    {
      businessId: BIZ_ID,
      businessName: "Accra Agent Hub",
      uid: BOB_UID,
      role: "OPERATOR",
      createdAt: new Date(Date.now() - 1000),
      updatedAt: new Date(Date.now() - 1000),
    }
  );
  await assertSucceeds(acceptBatch.commit());

  // Bob cannot self-promote or edit permissions/active
  await assertFails(
    bobDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .doc(BOB_UID)
      .update({
        role: "ADMIN",
        updatedAt: new Date(Date.now() - 500),
      })
  );
  await assertFails(
    bobDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .doc(BOB_UID)
      .update({
        permissions: ADMIN_PERMS,
        updatedAt: new Date(Date.now() - 500),
      })
  );

  // Bob CAN edit his own displayName
  await assertSucceeds(
    bobDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .doc(BOB_UID)
      .update({
        displayName: "Bob Operator",
        updatedAt: new Date(Date.now() - 500),
      })
  );

  // Admin queries members using adminUids array-contains
  await assertSucceeds(
    aliceDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .where("adminUids", "array-contains", ALICE_UID)
      .get()
  );

  // Bob cannot list business members as non-admin
  await assertFails(
    bobDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .where("adminUids", "array-contains", ALICE_UID)
      .get()
  );

  // Admin updates Bob's permissions & active flag
  await assertSucceeds(
    aliceDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .doc(BOB_UID)
      .update({
        permissions: {
          canRunTransactions: true,
          canEditCustomUssd: true,
          canViewHistory: true,
          canManageSettings: false,
        },
        active: false,
        updatedAt: new Date(Date.now() - 300),
      })
  );

  // Admin cannot demote or remove business owner
  await assertFails(
    aliceDb
      .collection("businesses")
      .doc(BIZ_ID)
      .collection("members")
      .doc(ALICE_UID)
      .delete()
  );
});
