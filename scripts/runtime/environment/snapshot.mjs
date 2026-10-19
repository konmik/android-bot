export function snapshot(view, now = Date.now()) {
  const conversation = view.conversation;
  const live = conversation.docs["pi.live"] ?? {};
  const inbox = conversation.docs["pi.inbox"]?.items ?? [];
  const messages = conversation.entries.flatMap(entry => entry.model ?? []);
  if (live.generation?.message) messages.push(live.generation.message);
  for (const tool of live.tools ?? []) {
    if (tool.entry === undefined && tool.output) {
      messages.push({ role: "toolResult", toolCallId: tool.callId, content: [{ type: "text", text: tool.output }] });
    }
  }
  const compaction = live.compactions?.[0];
  const retry = live.generation?.retry ?? compaction?.retry;
  const isStreaming = live.run !== undefined || inbox.length > 0;
  return {
    type: "snapshot",
    data: {
      messages,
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
