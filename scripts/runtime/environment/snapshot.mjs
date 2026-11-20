const nonBlankString = value => typeof value === "string" && value.trim() !== "";

function completedVisibleAssistant(message) {
  if (message.role !== "assistant" || message.isError || nonBlankString(message.errorMessage)
    || message.stopReason === "aborted" || message.stopReason === "error") return false;
  if (typeof message.content === "string") return nonBlankString(message.content);
  return Array.isArray(message.content) && message.content.some(block =>
    (block?.type === "text" && nonBlankString(block.text))
    || (block?.type === "image" && nonBlankString(block.mimeType)
      && (nonBlankString(block.data) || nonBlankString(block.path))));
}

export class MessageIdentities {
  aliases = new Map();
  frontier = new Set();
  live;

  project(slots, generation) {
    const active = new Set(slots.map(slot => slot.id));
    for (const id of this.aliases.keys()) {
      if (!active.has(id)) this.aliases.delete(id);
    }
    if (this.live) {
      const candidates = slots.filter(slot => !this.frontier.has(slot.id) && slot.message.role === "assistant");
      let matches = this.live.taskId === undefined ? [] : candidates.filter(slot => slot.taskId === this.live.taskId);
      const hasTaskMatch = matches.length > 0;
      if (matches.length > 1 && this.live.message.timestamp !== undefined) {
        matches = matches.filter(slot => slot.message.timestamp === this.live.message.timestamp);
      }
      if (!hasTaskMatch && this.live.message.timestamp !== undefined) {
        matches = candidates.filter(slot => slot.taskId === undefined
          && slot.message.timestamp === this.live.message.timestamp
          && JSON.stringify(slot.message.content) === JSON.stringify(this.live.message.content));
      }
      if (matches.length === 1 && ![...this.aliases.values()].includes(this.live.id)) {
        this.aliases.set(matches[0].id, this.live.id);
        this.live = undefined;
      }
    }
    this.frontier = active;
    const displayedId = id => this.aliases.get(id) ?? id;
    const messages = slots.map(slot => ({ ...slot.message, id: displayedId(slot.id) }));
    const completed = slots.findLast(slot => completedVisibleAssistant(slot.message));
    const completedAssistantMessage = completed ? { durableId: completed.id, messageId: displayedId(completed.id) } : null;
    if (generation) {
      this.live = undefined;
      if (!messages.some(message => message.id === generation.id)) {
        messages.push({ ...generation.message, id: generation.id });
        this.live = { ...generation, message: structuredClone(generation.message) };
      }
    }
    return { messages, completedAssistantMessage };
  }
}

export function snapshot(view, nativeStatus, now = Date.now(), history = {}) {
  const conversation = view.conversation;
  const live = conversation.docs["pi.live"] ?? {};
  const inbox = conversation.docs["pi.inbox"]?.items ?? [];
  const slots = conversation.entries.flatMap((entry, entryIndex) => (entry.model ?? []).map((message, modelIndex) => ({
    message,
    taskId: entry.byTaskId,
    id: `entry:${entry.id ?? entryIndex}:${modelIndex}`,
  })));
  const generation = live.generation?.message ? {
    message: live.generation.message,
    taskId: live.run?.taskId ?? (typeof live.run === "string" ? live.run : undefined),
    id: `generation:${live.run?.taskId ?? live.run ?? ""}:${live.generation.attempt ?? 0}:${live.generation.message.timestamp ?? ""}`,
  } : undefined;
  const { messages, completedAssistantMessage } = (history.identities ?? new MessageIdentities()).project(slots, generation);
  for (const tool of live.tools ?? []) {
    if (tool.entry === undefined && tool.output) {
      messages.push({ id: `tool:${tool.callId}`, role: "toolResult", toolCallId: tool.callId, content: [{ type: "text", text: tool.output }] });
    }
  }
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
      completedAssistantMessage,
      historyCursor: messages[start]?.id ?? null,
      hasOlderMessages: start > 0,
      isStreaming,
      thinkingLevel: conversation.docs["pi.agent"]?.thinkingLevel ?? "off",
      activity: nativeStatus.activity,
      activityMessage: nativeStatus.message,
    },
    ...(nativeStatus.reason !== undefined ? { reason: nativeStatus.reason } : {}),
    ...(nativeStatus.pollAt !== undefined ? { pollAt: nativeStatus.pollAt } : {}),
    ...(nativeStatus.toolName !== undefined ? { toolName: nativeStatus.toolName } : {}),
    ...(nativeStatus.retryAt !== undefined ? {
      attempt: nativeStatus.attempt,
      delayMs: Math.max(0, nativeStatus.retryAt - now),
    } : {}),
  };
}
