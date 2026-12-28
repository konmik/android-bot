import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, readdirSync, realpathSync, statSync, writeFileSync } from "node:fs";
import { basename, join, resolve } from "node:path";

const imageMime = /^image\/[a-z0-9.+-]+$/i;
const digest = bytes => createHash("sha256").update(bytes).digest("hex");

export class SessionImages {
  constructor(sessionDirectory, guestDirectory = sessionDirectory) {
    this.directory = join(sessionDirectory, "attachments");
    this.guestDirectory = `${guestDirectory.replace(/\/$/, "")}/attachments`;
    mkdirSync(this.directory, { recursive: true });
    if (realpathSync(this.directory) !== resolve(this.directory)) throw new Error("Invalid attachment storage directory.");
    this.directory = resolve(this.directory);
    this.files = new Map();
    this.references = new Map();
    for (const name of readdirSync(this.directory)) {
      const path = join(this.directory, name);
      if (realpathSync(path) === path && statSync(path).isFile()) {
        this.files.set(digest(readFileSync(path)), name);
      }
    }
  }

  prompt(message, images = []) {
    if (typeof message !== "string" || !Array.isArray(images)) throw new Error("Invalid prompt.");
    if (images.length === 0) return message;
    const content = message.trim() ? [{ type: "text", text: message }] : [];
    for (const image of images) {
      if (!image || typeof image.path !== "string" || !imageMime.test(image.mimeType ?? "")) {
        throw new Error("Invalid image attachment.");
      }
      const name = basename(image.path);
      if (image.path !== `${this.guestDirectory}/${name}` || name === "." || name === "..") {
        throw new Error("Image attachment must belong to this chat.");
      }
      const path = resolve(this.directory, name);
      if (realpathSync(path) !== path || !statSync(path).isFile()) throw new Error("Invalid image attachment file.");
      const bytes = readFileSync(path);
      if (!bytes.length) throw new Error("Image attachment is empty.");
      this.files.set(digest(bytes), name);
      content.push({ type: "image", data: bytes.toString("base64"), mimeType: image.mimeType });
    }
    return content;
  }

  messages(messages) {
    return messages.map(message => {
      if (!Array.isArray(message.content)) return message;
      return { ...message, content: message.content.map(block => {
        if (block.type !== "image" || typeof block.data !== "string") return block;
        const cached = this.references.get(block.data);
        if (cached?.mimeType === block.mimeType) return cached;
        const bytes = Buffer.from(block.data, "base64");
        const hash = digest(bytes);
        let name = this.files.get(hash);
        if (!name) {
          const extension = ({ "image/jpeg": "jpg", "image/png": "png", "image/gif": "gif", "image/webp": "webp" })[block.mimeType] ?? "image";
          name = `${hash}.${extension}`;
          writeFileSync(join(this.directory, name), bytes, { flag: "wx" });
          this.files.set(hash, name);
        }
        const reference = { type: "image", path: `${this.guestDirectory}/${name}`, mimeType: block.mimeType };
        this.references.set(block.data, reference);
        return reference;
      }) };
    });
  }
}
