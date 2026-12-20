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
    message: `Retrying ${compaction.trigger} compaction (attempt ${compaction.attempt + 1})...`,
    reason: compaction.trigger,
    attempt: compaction.attempt + 1,
    retryAt: compaction.retry.at,
  } : { activity: "compacting", message: `Compacting (${compaction.trigger})...`, reason: compaction.trigger };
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
  #publication = Promise.resolve();

  constructor(durable, images, runtime, send, fail, thinking) {
    this.#durable = durable;
    this.#images = images;
    this.#runtime = runtime;
    this.#send = send;
    this.#fail = fail;
    this.#thinking = thinking;
  }

  async #readView() {
    const { conversation, context } = this.#durable;
    const view = await conversation.watch(context);
    try {
      return view.value;
    } finally {
      await view.stop();
    }
  }

  async #snapshot(before) {
    const { conversation, context } = this.#durable;
    const revision = await this.#readView();
    const agent = await conversation.agent(context);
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

  async publish({ before, resetHistory = false, error } = {}) {
    if (this.#closed) return;
    const publication = this.#publication.then(async () => {
      if (this.#closed) return;
      if (resetHistory) {
        this.#historyStart = undefined;
        this.#identities = new MessageIdentities();
      }
      if (error !== undefined) this.#error = error;
      const event = await this.#snapshot(before);
      if (this.#closed) return;
      this.#send(event);
      return event;
    });
    this.#publication = publication.catch(() => {});
    return publication;
  }

  async command(command) {
    const durable = this.#durable;
    let responded = false;
    const respond = data => {
      this.#send({ id: command.id, type: "response", command: command.type, success: true, ...(data === undefined ? {} : { data }) });
      responded = true;
    };
    try {
      if (this.#closed) throw new Error("The session is closed.");
      if (command.type === "load_history") {
        await this.publish({ before: command.before });
      } else if (command.type === "prompt" || command.type === "steer") {
        await this.#runtime.refresh({ allowNetwork: false });
        if (command.type === "steer") {
          const { docs } = await this.#readView();
          if (workingStatus(docs["pi.live"] ?? {}).activity === "idle" && !docs["pi.inbox"]?.items?.length) {
            throw new Error("The session is no longer working.");
          }
        }
        let model;
        if (command.images?.length) {
          const { model: selected } = await durable.conversation.agent(durable.context);
          model = selected && this.#runtime.getModel(selected.provider, selected.modelId);
          if (model && !model.input.includes("image")) throw new Error("The selected model does not support images.");
        }
        let content = this.#images.prompt(command.message, command.images);
        if (command.images?.length) {
          content = await durable.fitPromptImages(content, model);
          if (this.#closed) throw new Error("The session is closed.");
        }
        const submission = await durable.conversation.submit({
          type: "input", content, whenBusy: command.type === "steer" ? "steer" : "reject",
          ...(command.type === "steer" ? { whenIdle: "reject" } : {}),
        }, durable.context);
        respond({ disposition: "accepted" });
        await this.publish({ error: null });
        void submission.wait(durable.context).then(async result => {
          if (this.#closed || result.status !== "unanswered" || result.reason === "aborted") return;
          const error = typeof result.detail === "string" ? result.detail : `The input was not answered (${result.reason}).`;
          await this.publish({ error });
        }).catch(error => {
          if (this.#closed) return;
          this.#fail(error);
        });
        return;
      } else if (command.type === "set_model") {
        await this.#runtime.refresh({ allowNetwork: false });
        if (!this.#runtime.getModel(command.model.provider, command.model.modelId)) throw new Error("The selected model is unavailable.");
        await durable.conversation.configure({ model: command.model }, durable.context);
        if (command.persist) await setDefaultModel(durable.settings, this.#runtime, command.model, this.#thinking);
        await this.publish();
      } else if (command.type === "abort" || command.type === "clear") {
        await durable.conversation.abort(durable.context);
        if (command.type === "clear") await durable.reset();
        await this.publish({ resetHistory: command.type === "clear", error: null });
      } else throw new Error("Unknown session command.");
      respond();
    } catch (error) {
      if (responded) throw error;
      this.#send({ id: command.id, type: "response", command: command.type, success: false, error: error.message });
    }
  }

  async close() {
    this.#closed = true;
    await this.#publication;
  }
}
