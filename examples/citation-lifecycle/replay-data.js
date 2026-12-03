window.citationReplay = {
  "history" : [ {
    "id" : "demo-message",
    "conversationId" : "demo-chat",
    "role" : "assistant",
    "content" : "先核对巡检时间段并补录，再提交复核。",
    "thinkingContent" : null,
    "thinkingDuration" : null,
    "vote" : null,
    "citations" : [ {
      "index" : 1,
      "chunkId" : "demo-chunk-03",
      "docId" : "demo-doc",
      "docName" : "《例行巡检手册》",
      "kbId" : "demo-kb",
      "kbName" : "运维示例库",
      "chunkIndex" : 2,
      "securityLevel" : 2,
      "score" : 0.91,
      "snippet" : "记录缺失时，先核对巡检时间段并补录，再提交复核。演示联系人 o***@example.org。"
    } ],
    "createTime" : null
  } ],
  "events" : [ {
    "name" : "meta",
    "payload" : {
      "conversationId" : "demo-chat",
      "taskId" : "demo-task"
    }
  }, {
    "name" : "sources",
    "payload" : [ {
      "index" : 1,
      "chunkId" : "demo-chunk-03",
      "docId" : "demo-doc",
      "docName" : "《例行巡检手册》",
      "kbId" : "demo-kb",
      "kbName" : "运维示例库",
      "chunkIndex" : 2,
      "securityLevel" : 2,
      "score" : 0.91,
      "snippet" : "记录缺失时，先核对巡检时间段并补录，再提交复核。演示联系人 o***@example.org。"
    } ]
  }, {
    "name" : "message",
    "payload" : {
      "type" : "response",
      "delta" : "先核对巡检时间段并补录，"
    }
  }, {
    "name" : "message",
    "payload" : {
      "type" : "response",
      "delta" : "再提交复核。"
    }
  }, {
    "name" : "finish",
    "payload" : {
      "messageId" : "demo-message"
    }
  }, {
    "name" : "done",
    "payload" : "[DONE]"
  } ],
  "question" : "例行巡检遇到记录缺失，先做什么？"
};
