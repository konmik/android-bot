import { MessageIdentities, snapshot } from "./snapshot.mjs";
import { setDefaultModel } from "./models.mjs";

export function workingStatus(live) {
  const generation = live.generation;
  if (generation?.retry !== undefined) return {
    activity: "retrying",
    message: `Retrying (attempt ${generation.attempt + 1}): ${generation.retry.error}`,
    attempt: generation.attempt + 1,
    retryAt: generation.retry.at,
  };
  if (generation?.deferred !== undefined) return {
    activity: "waiting", message: "Waiting for deferred response...", pollAt: generation.deferred.pollAt,
  };
  const compaction = live.compactions?.[0];
  if (compaction !== undefined) return compaction.retry !== undefined ? {
    activity: "retrying",
    message: `Retrying ${compaction.reason} compaction (attempt ${compaction.attempt + 1})...`,
    reason: compaction.reason,
    attempt: compaction.attempt + 1,
    retryAt: compaction.retry.at,
  } : { activity: "compacting", message: `Compacting (${compaction.reason})...`, reason: compaction.reason };
  const tool = live.tools?.find(slot => slot.status === "running");
  if (tool !== undefined) return {
    activity: "running_tool", message: `Running ${tool.name}...`, toolName: tool.name,
  };
  return live.run !== undefined ? { activity: "working", message: "Working..." } : { activity: "idle", message: "" };
}

export class ConversationCommands {
  #durable;
  #images;
  #runtime;
  #send;
  #fail;
  #thinking;
  #identities = new MessageIdentities();
  #historyStart;
  #error;
  #closed = false;
  #publications = new Set();

  constructor(durable, images, runtime, send, fail, thinking) {
    this.#durable = durable;
    this.#images = images;
    this.#runtime = runtime;
    this.#send = send;
    this.#fail = fail;
    this.#thinking = thinking;
  }

  async snapshot(before) {
    const { conversation, context } = this.#durable;
    const view = await conversation.watch(context);
    let revision;
    let agent;
    try {
      revision = view.value;
      agent = await conversation.agent(context);
    } finally {
      await view.stop();
    }
    const last = revision.entries.at(-1);
    const entries = last ? (await conversation.context(context, { at: last.id })).entries : [];
    const status = workingStatus(revision.docs["pi.live"] ?? {});
    const event = snapshot({ conversation: { ...revision, entries } }, status, Date.now(), { start: this.#historyStart, before, identities: this.#identities });
    event.data.isBusy = event.data.isStreaming || status.activity !== "idle";
    event.data.messages = this.#images.messages(event.data.messages);
    event.data.model = agent.model;
    event.data.modelName = agent.model && this.#runtime.getModelName(agent.model.provider, agent.model.modelId);
    event.data.thinkingLevel = agent.thinkingLevel;
    this.#historyStart = event.data.historyCursor;
    if (this.#error) event.error = this.#error;
    return event;
  }

  async publish() {
    if (this.#closed) return;
    const publication = this.snapshot();
    this.#publications.add(publication);
    try {
      const event = await publication;
      if (!this.#closed) this.#send(event);
    } finally {
      this.#publications.delete(publication);
    }
  }

  async command(command) {
    const durable = this.#durable;
    let responded = false;
    const respond = data => {
      this.#send({ id: command.id, type: "response", command: command.type, success: true, data });
      responded = true;
    };
    try {
      if (this.#closed) throw new Error("The session is closed.");
      if (["get_state", "get_messages", "load_history"].includes(command.type)) {
        this.#send({ ...await this.snapshot(command.before), id: command.id, type: "response", command: command.type, success: true });
      } else if (command.type === "prompt" || command.type === "steer") {
        await this.#runtime.refresh({ allowNetwork: false });
        const state = (await this.snapshot()).data;
        if (command.type === "steer" && !state.isBusy) throw new Error("The session is no longer working.");
        const selected = state.model;
        const model = selected && this.#runtime.getModel(selected.provider, selected.modelId);
        if (command.images?.length && model && !model.input.includes("image")) throw new Error("The selected model does not support images.");
        const content = this.#images.prompt(command.message, command.images);
        const submission = await durable.conversation.submit({
          type: "input", content, whenBusy: command.type === "steer" ? "steer" : "reject",
          ...(command.type === "steer" ? { whenIdle: "reject" } : {}),
        }, durable.context);
        this.#error = undefined;
        respond({ disposition: "accepted" });
        await this.publish();
        void submission.wait(durable.context).then(async result => {
          if (this.#closed || result.status !== "unanswered" || result.reason === "aborted") return;
          this.#error = typeof result.detail === "string" ? result.detail : `The input was not answered (${result.reason}).`;
          await this.publish();
        }).catch(error => {
          if (this.#closed) return;
          this.#fail(error);
        });
      } else if (command.type === "set_model") {
        await this.#runtime.refresh({ allowNetwork: false });
        if (!this.#runtime.getModel(command.model.provider, command.model.modelId)) throw new Error("The selected model is unavailable.");
        await durable.conversation.configure({ model: command.model }, durable.context);
        if (command.persist) await setDefaultModel(durable.settings, this.#runtime, command.model, this.#thinking);
        respond({});
        await this.publish();
      } else if (command.type === "abort" || command.type === "clear") {
        await durable.conversation.abort(durable.context);
        if (command.type === "clear") {
          await durable.reset();
          this.#historyStart = undefined;
          this.#identities = new MessageIdentities();
        }
        this.#error = undefined;
        this.#send({ ...await this.snapshot(), id: command.id, type: "response", command: command.type, success: true });
        responded = true;
        await this.publish();
      } else throw new Error("Unknown session command.");
    } catch (error) {
      if (responded) throw error;
      this.#send({ id: command.id, type: "response", command: command.type, success: false, error: error.message });
    }
  }

  async close() {
    this.#closed = true;
    await Promise.allSettled(this.#publications);
  }
}
