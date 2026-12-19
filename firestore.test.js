const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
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

function validConversation(uid, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    title: "Quantum computing basics",
    lastMessagePreview: "Qubits use superposition to process probabilities.",
    searchMode: "SEARCH",
    messageCount: 2,
    pinned: false,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function validMessage(uid, conversationId, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    conversationId,
    role: "ASSISTANT",
    content: "Quantum bits (qubits) can represent both 0 and 1 simultaneously.",
    mode: "SEARCH",
    followUps: ["How does entanglement work?", "What are real-world uses?"],
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

test("Unauthenticated users cannot read or write conversations or messages", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("conversations").get());
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_1")
      .set(validConversation(ALICE_UID))
  );
  await assertFails(
    unauthDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_1")
      .collection("messages").doc("msg_1")
      .set(validMessage(ALICE_UID, "conv_1"))
  );
});

test("Owner can list empty collections, create, rename, pin, and delete conversations", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const convRef = aliceDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_1");

  // Empty list query matches repository observeConversations()
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations")
      .orderBy("updatedAt", "desc").get()
  );

  await assertSucceeds(convRef.set(validConversation(ALICE_UID)));

  // Partial update: rename & pin while keeping createdAt unchanged
  await assertSucceeds(
    convRef.update({
      title: "Quantum Physics Primer",
      pinned: true,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject ghost field
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_ghost")
      .set(validConversation(ALICE_UID, { isAdmin: true }))
  );

  // Reject @DocumentId `id` field inside document body
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_id")
      .set(validConversation(ALICE_UID, { id: "conv_id" }))
  );

  // Reject immutable createdAt modification
  await assertFails(
    convRef.update({
      createdAt: new Date(Date.now() - 100),
      updatedAt: new Date(Date.now() - 100),
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_future")
      .set(validConversation(ALICE_UID, { createdAt: new Date(Date.now() + 60000) }))
  );

  // Reject oversized title
  await assertFails(
    convRef.update({
      title: "a".repeat(121),
      updatedAt: new Date(Date.now() - 100),
    })
  );

  await assertSucceeds(convRef.delete());
});

test("Owner can create, update, list, and delete messages with followUps and attachmentLabel", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const convRef = aliceDb.collection("users").doc(ALICE_UID).collection("conversations").doc("conv_1");
  await assertSucceeds(convRef.set(validConversation(ALICE_UID)));

  const msgRef = convRef.collection("messages").doc("msg_1");
  await assertSucceeds(
    msgRef.set(validMessage(ALICE_UID, "conv_1", { role: "USER", attachmentLabel: "Attached photo", followUps: [] }))
  );

  // List matches repository observeMessages()
  await assertSucceeds(
    convRef.collection("messages").orderBy("createdAt", "asc").get()
  );

  // Update assistant content & followUps
  await assertSucceeds(
    msgRef.update({
      content: "Updated synthesized answer.",
      followUps: ["Next question"],
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Reject role mutation
  await assertFails(
    msgRef.update({
      role: "ASSISTANT",
      updatedAt: new Date(Date.now() - 400),
    })
  );

  // Reject too many followUps
  await assertFails(
    msgRef.update({
      followUps: ["1", "2", "3", "4", "5", "6"],
      updatedAt: new Date(Date.now() - 400),
    })
  );

  // Reject mismatched conversationId
  await assertFails(
    convRef.collection("messages").doc("msg_bad")
      .set(validMessage(ALICE_UID, "other_conv"))
  );

  await assertSucceeds(msgRef.delete());
});

test("Cross-user access is strictly denied for conversations and messages", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const bobConv = ctx.firestore().collection("users").doc(BOB_UID).collection("conversations").doc("bob_c1");
    await bobConv.set(validConversation(BOB_UID));
    await bobConv.collection("messages").doc("bob_m1").set(validMessage(BOB_UID, "bob_c1"));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobConvRef = aliceDb.collection("users").doc(BOB_UID).collection("conversations").doc("bob_c1");
  await assertFails(bobConvRef.get());
  await assertFails(aliceDb.collection("users").doc(BOB_UID).collection("conversations").get());
  await assertFails(bobConvRef.update({ title: "Hijacked", updatedAt: new Date(Date.now() - 500) }));
  await assertFails(bobConvRef.delete());
  await assertFails(bobConvRef.collection("messages").get());
  await assertFails(bobConvRef.collection("messages").doc("bob_m1").delete());

  // Spoofing another userId inside own path also fails
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).collection("conversations").doc("spoof")
      .set(validConversation(BOB_UID))
  );
});
