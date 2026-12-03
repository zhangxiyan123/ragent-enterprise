(function () {
  "use strict";

  const replay = window.citationReplay;
  const get = id => document.getElementById(id);
  const trace = get("trace");
  const citation = get("citation");
  const nextButton = get("next");
  const restoreButton = get("restore");
  const labels = {
    meta: "收到会话与任务标识",
    sources: "收到引用列表，正文尚未到达",
    message: "追加回答增量",
    finish: "收到已保存的消息 ID",
    done: "流结束，可以回读历史",
    "history API": "清除当前界面状态，用历史接口记录恢复"
  };

  let position;
  let body;
  let sources;
  let messageId;

  function showMessage() {
    get("body").textContent = body || "等待回答…";
    get("identity").textContent = messageId ? "消息 ID · " + messageId : "等待保存消息";
    const first = sources[0];
    citation.hidden = !first;
    if (first) {
      get("reference").textContent = "[" + first.index + "] " + first.docName;
      get("chunk-meta").textContent = first.kbName + " · L" + first.securityLevel +
        " · 分块 " + (first.chunkIndex + 1) + " · chunkId " + first.chunkId;
      get("snippet").textContent = first.snippet;
    }
  }

  function record(name, payload) {
    const entry = document.createElement("li");
    const code = document.createElement("code");
    code.textContent = name;
    entry.append(code, document.createTextNode(" " + labels[name]));
    trace.append(entry);
    get("current").textContent = labels[name];
    get("payload").textContent = JSON.stringify(payload, null, 2);
  }

  function reset() {
    position = 0;
    body = "";
    sources = [];
    messageId = "";
    trace.replaceChildren();
    get("current").textContent = "等待重放";
    get("payload").textContent = "{}";
    citation.open = false;
    nextButton.disabled = false;
    restoreButton.disabled = true;
    showMessage();
  }

  function takeNext() {
    if (position >= replay.events.length) return;
    const { name, payload } = replay.events[position++];
    if (name === "sources") sources = payload;
    if (name === "message" && payload.type === "response") body += payload.delta;
    if (name === "finish") messageId = payload.messageId;
    record(name, payload);
    showMessage();
    nextButton.disabled = position === replay.events.length;
    restoreButton.disabled = name !== "done";
  }

  function restore() {
    const saved = replay.history.find(message => message.id === messageId);
    if (!saved) return;
    body = saved.content;
    sources = saved.citations ?? [];
    messageId = saved.id;
    citation.open = false;
    showMessage();
    record("history API", saved);
    restoreButton.disabled = true;
  }

  if (!replay) {
    get("current").textContent = "未加载回放数据。请从下载的完整案例目录打开。";
    nextButton.disabled = true;
    get("reset").disabled = true;
    return;
  }

  get("question").textContent = replay.question;
  nextButton.addEventListener("click", takeNext);
  restoreButton.addEventListener("click", restore);
  get("reset").addEventListener("click", reset);
  reset();
})();
