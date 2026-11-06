import { MessageIdentities, snapshot } from "./snapshot.mjs";
import { setDefaultModel } from "./models.mjs";

export function workingStatus(live, inbox = []) {
  if (live.generation?.retry || live.compactions?.some(compaction => compaction.retry)) {
    return { activity: "retrying", message: "Retrying..." };
  }
  if (live.compactions?.length) return { activity: "compacting", message: "Compacting conversation..." };
  return live.run !== undefined || inbox.length ? { activity: "working", message: "" } : { activity: "idle", message: "" };
}

export class ConversationCommands {
  #durable;
  #images;
  #runtime;
  #send;
  #fail;
  #identities = new MessageIdentities();
  #historyStart;
  #error;
  #closed = false;

  constructor(durable, images, runtime, send, fail) {
    this.#durable = durable;
    this.#images = images;
    this.#runtime = runtime;
    this.#send = send;
    this.#fail = fail;
  }

  snapshot(before) {
    const conversation = this.#durable.view.value;
    const status = workingStatus(conversation.docs["pi.live"] ?? {}, conversation.docs["pi.inbox"]?.items);
    const event = snapshot({ conversation }, status, Date.now(), { start: this.#historyStart, before, identities: this.#identities });
    event.data.isBusy = event.data.isStreaming || status.activity !== "idle";
    event.data.messages = this.#images.messages(event.data.messages);
    event.data.model = conversation.docs["pi.agent"]?.model;
    this.#historyStart = event.data.historyCursor;
    if (this.#error) event.error = this.#error;
    return event;
  }

  publish() { this.#send(this.snapshot()); }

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
        this.#send({ ...this.snapshot(command.before), id: command.id, type: "response", command: command.type, success: true });
      } else if (command.type === "prompt" || command.type === "steer") {
        await this.#runtime.refresh({ allowNetwork: false });
        const state = this.snapshot().data;
        if (command.type === "steer" && !state.isBusy) throw new Error("The session is no longer working.");
        const selected = state.model;
        const model = selected && this.#runtime.getModel(selected.provider, selected.modelId);
        if (command.images?.length && model && !model.input.includes("image")) throw new Error("The selected model does not support images.");
        const content = this.#images.prompt(command.message, command.images);
        const submission = await durable.conversation.submit({ type: "input", content, whenBusy: command.type === "steer" ? "steer" : "reject" }, durable.context);
        this.#error = undefined;
        respond({ disposition: "accepted" });
        this.publish();
        void submission.wait(durable.context).then(result => {
          if (this.#closed || result.status !== "unanswered" || result.reason === "aborted") return;
          this.#error = typeof result.detail === "string" ? result.detail : `The input was not answered (${result.reason}).`;
          this.publish();
        }).catch(error => {
          if (this.#closed) return;
          this.#fail(error);
        });
      } else if (command.type === "set_model") {
        await this.#runtime.refresh({ allowNetwork: false });
        if (!this.#runtime.getModel(command.model.provider, command.model.modelId)) throw new Error("The selected model is unavailable.");
        await durable.conversation.configure({ model: command.model }, durable.context);
        if (command.persist) await setDefaultModel(durable.settings, this.#runtime, command.model);
        respond({});
        this.publish();
      } else if (command.type === "abort" || command.type === "clear") {
        await durable.conversation.abort(durable.context);
        if (command.type === "clear") {
          await durable.conversation.reset(undefined, durable.context);
          this.#historyStart = undefined;
          this.#identities = new MessageIdentities();
        }
        this.#error = undefined;
        this.#send({ ...this.snapshot(), id: command.id, type: "response", command: command.type, success: true });
        responded = true;
        this.publish();
      } else throw new Error("Unknown session command.");
    } catch (error) {
      if (responded) throw error;
      this.#send({ id: command.id, type: "response", command: command.type, success: false, error: error.message });
    }
  }

  close() { this.#closed = true; }
}
