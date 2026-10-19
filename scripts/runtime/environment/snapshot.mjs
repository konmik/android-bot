export function snapshot(view, now = Date.now(), history = {}) {
  const conversation = view.conversation;
  const live = conversation.docs["pi.live"] ?? {};
  const inbox = conversation.docs["pi.inbox"]?.items ?? [];
  const messages = conversation.entries.flatMap((entry, entryIndex) => (entry.model ?? []).map((message, modelIndex) => ({
    ...message,
    id: `entry:${entry.id ?? entryIndex}:${modelIndex}`,
  })));
  if (live.generation?.message) {
    messages.push({
      ...live.generation.message,
      id: `generation:${live.run?.taskId ?? live.run ?? ""}:${live.generation.attempt ?? 0}:${conversation.entries.at(-1)?.id ?? conversation.entries.length}`,
    });
  }
  for (const tool of live.tools ?? []) {
    if (tool.entry === undefined && tool.output) {
      messages.push({ id: `tool:${tool.callId}`, role: "toolResult", toolCallId: tool.callId, content: [{ type: "text", text: tool.output }] });
    }
  }
  const compaction = live.compactions?.[0];
  const retry = live.generation?.retry ?? compaction?.retry;
  const isStreaming = live.run !== undefined || inbox.length > 0;
  const limit = Number.isInteger(history.limit) && history.limit > 0 ? history.limit : 50;
  const retained = typeof history.start === "string" ? messages.findIndex(message => message.id === history.start) : -1;
  const before = typeof history.before === "string" ? messages.findIndex(message => message.id === history.before) : -1;
  let start = retained >= 0 ? retained : Math.max(0, messages.length - limit);
  if (before >= 0) start = Math.min(start, Math.max(0, before - limit));
  if (start > 0) {
    const turnStart = messages.slice(0, start + 1).findLastIndex(message => message.role === "user");
    start = Math.max(0, turnStart);
  }
  return {
    type: "snapshot",
    data: {
      messages: messages.slice(start),
      historyCursor: messages[start]?.id ?? null,
      hasOlderMessages: start > 0,
      isStreaming,
      thinkingLevel: conversation.docs["pi.agent"]?.thinkingLevel ?? "off",
      activity: retry ? "retrying" : compaction ? "compacting" : isStreaming ? "working" : "idle",
    },
    ...(compaction ? { reason: compaction.reason } : {}),
    ...(retry ? {
      attempt: (live.generation?.attempt ?? compaction?.attempt ?? 0) + 1,
      delayMs: Math.max(0, retry.at - now),
    } : {}),
  };
}
