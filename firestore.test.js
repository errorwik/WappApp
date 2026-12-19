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

test("Phase 6 Business Sync: active members sync scoped data; outsiders & unauthorized operators denied; PIN field rejected", async () => {
  const aliceDb = verifiedCtx(ALICE_UID, ALICE_EMAIL);
  const bobDb = verifiedCtx(BOB_UID, BOB_EMAIL);
  const outsiderDb = verifiedCtx("outsider_999", "outsider@wapp.gh");
  const past = new Date(Date.now() - 5000);

  // Seed business + Admin Alice + Active Operator Bob (canRunTransactions + canViewHistory, NOT settings/custom USSD)
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminCtx = ctx.firestore();
    await adminCtx.collection("businesses").doc(BIZ_ID).set({
      name: "Accra Agent Hub",
      ownerUid: ALICE_UID,
      adminUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    });
    await adminCtx.collection("businesses").doc(BIZ_ID).collection("members").doc(ALICE_UID).set({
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
    });
    await adminCtx.collection("businesses").doc(BIZ_ID).collection("members").doc(BOB_UID).set({
      businessId: BIZ_ID,
      uid: BOB_UID,
      email: BOB_EMAIL,
      displayName: "Bob",
      role: "OPERATOR",
      permissions: DEFAULT_PERMS,
      active: true,
      adminUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    });
  });

  // 1. Transactions: Bob can create & list his own transaction
  await assertSucceeds(
    bobDb.collection("businesses").doc(BIZ_ID).collection("transactions").doc("tx_1").set({
      businessId: BIZ_ID,
      operatorUid: BOB_UID,
      type: "Cash In",
      number: "0244123456",
      amountPesewas: 15000,
      reference: "TXN881",
      simSlot: 0,
      network: "MTN Ghana",
      description: "Cash In 150.00",
      status: "SUCCESS",
      responseText: "Completed",
      timestampMillis: Date.now() - 2000,
      clientUpdatedAtMillis: Date.now() - 1000,
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertSucceeds(
    bobDb.collection("businesses").doc(BIZ_ID).collection("transactions").get()
  );

  // Outsider cannot read or write transactions
  await assertFails(
    outsiderDb.collection("businesses").doc(BIZ_ID).collection("transactions").get()
  );

  // Storing a forbidden PIN field is strictly rejected
  await assertFails(
    aliceDb.collection("businesses").doc(BIZ_ID).collection("transactions").doc("tx_pin").set({
      businessId: BIZ_ID,
      operatorUid: ALICE_UID,
      type: "Cash In",
      number: "0244123456",
      amountPesewas: 1000,
      pin: "1234",
      simSlot: 0,
      network: "MTN Ghana",
      description: "Bad PIN tx",
      status: "SUCCESS",
      responseText: "OK",
      timestampMillis: Date.now() - 2000,
      clientUpdatedAtMillis: Date.now() - 1000,
      createdAt: past,
      updatedAt: past,
    })
  );

  // 2. Workflows & Limits: Admin succeeds, Operator without permission is denied
  await assertSucceeds(
    aliceDb.collection("businesses").doc(BIZ_ID).collection("workflows").doc("wf_1").set({
      businessId: BIZ_ID,
      name: "Agent Float",
      ussdCode: "*171#",
      stepsString: "6, 1, <pin>",
      simSlot: 0,
      stepByStep: true,
      systemDefault: false,
      transactionType: "CUSTOM",
      version: 1,
      clientUpdatedAtMillis: Date.now() - 1000,
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertFails(
    bobDb.collection("businesses").doc(BIZ_ID).collection("workflows").doc("wf_2").set({
      businessId: BIZ_ID,
      name: "Unauthorized Flow",
      ussdCode: "*171#",
      stepsString: "1, <pin>",
      simSlot: 0,
      stepByStep: true,
      systemDefault: false,
      transactionType: "CUSTOM",
      version: 1,
      clientUpdatedAtMillis: Date.now() - 1000,
      createdAt: past,
      updatedAt: past,
    })
  );

  await assertSucceeds(
    aliceDb.collection("businesses").doc(BIZ_ID).collection("limits").doc("lim_cash_in").set({
      businessId: BIZ_ID,
      transactionType: "Cash In",
      perTransactionMaxPesewas: 50000,
      dailyMaxPesewas: 200000,
      weeklyMaxPesewas: 0,
      monthlyMaxPesewas: 0,
      enforcementMode: "BLOCK",
      clientUpdatedAtMillis: Date.now() - 1000,
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertFails(
    bobDb.collection("businesses").doc(BIZ_ID).collection("limits").doc("lim_cash_in").update({
      enforcementMode: "WARN",
      clientUpdatedAtMillis: Date.now(),
      updatedAt: new Date(Date.now() - 1000),
    })
  );

  // 3. Contacts: both Admin and active Operator can sync contacts; outsider denied
  await assertSucceeds(
    bobDb.collection("businesses").doc(BIZ_ID).collection("contacts").doc("c_1").set({
      businessId: BIZ_ID,
      name: "Kwame Customer",
      phone: "0244123456",
      description: "Regular",
      clientUpdatedAtMillis: Date.now() - 1000,
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertFails(outsiderDb.collection("businesses").doc(BIZ_ID).collection("contacts").get());

  // 4. Audit logs: append-only (members create own log, only Admin reads, nobody updates/deletes)
  await assertSucceeds(
    bobDb.collection("businesses").doc(BIZ_ID).collection("auditLogs").doc("log_1").set({
      businessId: BIZ_ID,
      actorUid: BOB_UID,
      action: "SYNC_RUN",
      targetType: "BUSINESS",
      targetId: BIZ_ID,
      previousValue: "",
      newValue: "Synced 1 tx",
      note: "Operator sync",
      timestampMillis: Date.now() - 1000,
      createdAt: past,
    })
  );
  await assertSucceeds(aliceDb.collection("businesses").doc(BIZ_ID).collection("auditLogs").get());
  await assertFails(bobDb.collection("businesses").doc(BIZ_ID).collection("auditLogs").get());
  await assertFails(
    aliceDb.collection("businesses").doc(BIZ_ID).collection("auditLogs").doc("log_1").delete()
  );
});

test("Agent Messaging: directory blocks listing, mutual accept required, blocking halts DMs, self-chat works, PIN fields rejected", async () => {
  const aliceDb = verifiedCtx(ALICE_UID, ALICE_EMAIL);
  const bobDb = verifiedCtx(BOB_UID, BOB_EMAIL);
  const outsiderDb = verifiedCtx("outsider_999", "outsider@wapp.gh");
  const past = new Date(Date.now() - 5000);
  const reqId = ALICE_UID < BOB_UID ? `${ALICE_UID}_${BOB_UID}` : `${BOB_UID}_${ALICE_UID}`;
  const dmConvId = `dm_${reqId}`;
  const selfConvId = `self_${ALICE_UID}`;

  // 1. Agent Directory: exact get allowed, list denied, spoofing another UID denied
  await assertSucceeds(
    aliceDb.collection("agentDirectory").doc("WAPP-AL1C-01").set({
      uid: ALICE_UID,
      agentCode: "WAPP-AL1C-01",
      displayName: "Alice Agent",
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertSucceeds(bobDb.collection("agentDirectory").doc("WAPP-AL1C-01").get());
  await assertFails(bobDb.collection("agentDirectory").get());
  await assertFails(
    bobDb.collection("agentDirectory").doc("WAPP-FAKE-99").set({
      uid: ALICE_UID,
      agentCode: "WAPP-FAKE-99",
      displayName: "Spoof",
      createdAt: past,
      updatedAt: past,
    })
  );

  // 2. Self Chat: owner can create conversation and save text + PIN-free receipt; outsider denied
  await assertSucceeds(
    aliceDb.collection("conversations").doc(selfConvId).set({
      kind: "SELF",
      participants: [ALICE_UID],
      lastSenderUid: ALICE_UID,
      lastMessagePreview: "Float reminder",
      lastMessageAtMillis: Date.now() - 1000,
      messageCount: 1,
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertSucceeds(
    aliceDb.collection("conversations").doc(selfConvId).collection("messages").doc("m_self_1").set({
      conversationId: selfConvId,
      senderUid: ALICE_UID,
      participants: [ALICE_UID],
      messageType: "TEXT",
      body: "Call 0244123456 for float",
      clientSentAtMillis: Date.now() - 1000,
      readByUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertFails(bobDb.collection("conversations").doc(selfConvId).get());
  await assertFails(
    bobDb.collection("conversations").doc(selfConvId).collection("messages").doc("m_self_1").get()
  );

  // 3. Direct chat MUST be denied BEFORE mutual acceptance
  await assertFails(
    aliceDb.collection("conversations").doc(dmConvId).set({
      kind: "DIRECT",
      participants: [ALICE_UID, BOB_UID],
      requestId: reqId,
      lastSenderUid: ALICE_UID,
      lastMessagePreview: "Hello stranger",
      lastMessageAtMillis: Date.now() - 1000,
      messageCount: 1,
      createdAt: past,
      updatedAt: past,
    })
  );

  // 4. Alice sends connection request to Bob; Alice CANNOT self-accept
  await assertSucceeds(
    aliceDb.collection("agentRequests").doc(reqId).set({
      fromUid: ALICE_UID,
      toUid: BOB_UID,
      fromName: "Alice Agent",
      toName: "Bob Agent",
      fromCode: "WAPP-AL1C-01",
      participants: [ALICE_UID, BOB_UID],
      status: "PENDING",
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertFails(
    aliceDb.collection("agentRequests").doc(reqId).update({
      status: "ACCEPTED",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  // Outsider cannot read request
  await assertFails(outsiderDb.collection("agentRequests").doc(reqId).get());

  // 5. Bob accepts request -> direct conversation + messages succeed
  await assertSucceeds(
    bobDb.collection("agentRequests").doc(reqId).update({
      status: "ACCEPTED",
      updatedAt: new Date(Date.now() - 500),
    })
  );
  await assertSucceeds(
    aliceDb.collection("conversations").doc(dmConvId).set({
      kind: "DIRECT",
      participants: [ALICE_UID, BOB_UID],
      requestId: reqId,
      lastSenderUid: ALICE_UID,
      lastMessagePreview: "Sent receipt",
      lastMessageAtMillis: Date.now() - 400,
      messageCount: 1,
      createdAt: past,
      updatedAt: past,
    })
  );
  await assertSucceeds(
    aliceDb.collection("conversations").doc(dmConvId).collection("messages").doc("m_dm_1").set({
      conversationId: dmConvId,
      senderUid: ALICE_UID,
      participants: [ALICE_UID, BOB_UID],
      requestId: reqId,
      messageType: "RECEIPT",
      body: "Cash In GHS 250.00",
      receiptTxId: "tx_123",
      receiptType: "Cash In",
      receiptNumber: "0244123456",
      receiptAmountPesewas: 25000,
      receiptStatus: "SUCCESS",
      receiptReference: "MTN-884102",
      clientSentAtMillis: Date.now() - 400,
      readByUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    })
  );

  // Scoped query succeeds for participant; outsider denied on list and get
  await assertSucceeds(
    bobDb.collection("conversations").doc(dmConvId).collection("messages").where("participants", "array-contains", BOB_UID).get()
  );
  await assertFails(
    outsiderDb.collection("conversations").doc(dmConvId).collection("messages").where("participants", "array-contains", "outsider_999").get()
  );
  await assertFails(
    outsiderDb.collection("conversations").doc(dmConvId).collection("messages").where("participants", "array-contains", BOB_UID).get()
  );
  await assertFails(
    outsiderDb.collection("conversations").doc(dmConvId).collection("messages").doc("m_dm_1").get()
  );

  // Forbidden PIN field on message strictly rejected
  await assertFails(
    aliceDb.collection("conversations").doc(dmConvId).collection("messages").doc("m_pin").set({
      conversationId: dmConvId,
      senderUid: ALICE_UID,
      participants: [ALICE_UID, BOB_UID],
      requestId: reqId,
      messageType: "TEXT",
      body: "My PIN",
      pin: "1234",
      clientSentAtMillis: Date.now() - 300,
      readByUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    })
  );

  // Message body cannot be altered; read receipt update allowed
  await assertFails(
    bobDb.collection("conversations").doc(dmConvId).collection("messages").doc("m_dm_1").update({
      body: "Tampered GHS 9999",
      updatedAt: new Date(Date.now() - 200),
    })
  );
  await assertSucceeds(
    bobDb.collection("conversations").doc(dmConvId).collection("messages").doc("m_dm_1").update({
      readByUids: [ALICE_UID, BOB_UID],
      updatedAt: new Date(Date.now() - 200),
    })
  );

  // 6. Bob blocks Alice -> Alice can no longer send messages or unblock herself
  await assertSucceeds(
    bobDb.collection("agentRequests").doc(reqId).update({
      status: "BLOCKED",
      blockedByUid: BOB_UID,
      updatedAt: new Date(Date.now() - 100),
    })
  );
  await assertFails(
    aliceDb.collection("agentRequests").doc(reqId).update({
      status: "ACCEPTED",
      updatedAt: new Date(Date.now() - 50),
    })
  );
  await assertFails(
    aliceDb.collection("conversations").doc(dmConvId).collection("messages").doc("m_blocked").set({
      conversationId: dmConvId,
      senderUid: ALICE_UID,
      participants: [ALICE_UID, BOB_UID],
      requestId: reqId,
      messageType: "TEXT",
      body: "Should be blocked",
      clientSentAtMillis: Date.now() - 50,
      readByUids: [ALICE_UID],
      createdAt: past,
      updatedAt: past,
    })
  );
});
