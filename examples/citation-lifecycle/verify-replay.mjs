import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { createStreamResponse } from "../../frontend/src/hooks/useStreamResponse.ts";

function readReplay(url) {
  const script = readFileSync(url, "utf8").trim();
  const prefix = "window.citationReplay = ";
  assert.ok(script.startsWith(prefix) && script.endsWith(";"), "Unexpected replay format");
  return JSON.parse(script.slice(prefix.length, -1));
}

const base = import.meta.url;
const replay = readReplay(new URL("./replay-data.js", base));
const generated = new URL("../../bootstrap/target/citation-lifecycle-replay.js", base);
if (existsSync(generated)) assert.deepEqual(replay, readReplay(generated), "Shipped replay differs from backend output");
const wire = replay.events.map(({ name, payload }) =>
  "event: " + name + "\ndata: " + JSON.stringify(payload) + "\n\n").join("");
const bytes = new TextEncoder().encode(wire);

let streamedSources;
let answer = "";
let messageId;
const parsedOrder = [];
const originalFetch = globalThis.fetch;
globalThis.fetch = async (_url, options) => {
  assert.equal(options.headers.Accept, "text/event-stream");
  return new Response(new ReadableStream({
    start(controller) {
      for (let offset = 0; offset < bytes.length; offset += 7) controller.enqueue(bytes.slice(offset, offset + 7));
      controller.close();
    }
  }), { headers: { "content-type": "text/event-stream" } });
};

try {
  await createStreamResponse({ url: "https://fixture.invalid/stream", retryCount: 0 }, {
    onEvent: name => parsedOrder.push(name),
    onSources: value => { streamedSources = value; },
    onFinish: value => { messageId = value.messageId; },
    onMessage: value => { answer += value.delta; }
  }).start();
} finally {
  globalThis.fetch = originalFetch;
}

assert.deepEqual(parsedOrder, ["meta", "sources", "message", "message", "finish", "done"]);
assert.equal(replay.history.length, 1);
assert.equal(streamedSources.length, 1);
assert.equal(messageId, replay.history[0].id);
assert.equal(answer, replay.history[0].content);
assert.deepEqual(streamedSources, replay.history[0].citations);
assert.match(streamedSources[0].snippet, /o\*\*\*@example\.org/);
assert.doesNotMatch(streamedSources[0].snippet, /ops@example\.org/);
console.log("PASS: real frontend SSE parser, event order, message ID and matching redacted citation");
