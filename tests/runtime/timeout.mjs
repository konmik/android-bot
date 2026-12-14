import { writeSync } from "node:fs";
import { beforeEach } from "node:test";
import { isMainThread, Worker, workerData } from "node:worker_threads";

if (isMainThread) {
  const timeout = Number(process.env.LOCAL_TEST_TIMEOUT_MS);
  beforeEach(t => {
    const timer = new Worker(new URL(import.meta.url), {
      execArgv: [],
      workerData: { name: t.fullName, deadline: Date.now() + timeout },
    });
    t.after(() => timer.terminate());
  });
} else if (workerData?.deadline) {
  setTimeout(() => {
    writeSync(2, `Test timed out: ${workerData.name}\n`);
    process.kill(process.pid, "SIGKILL");
  }, workerData.deadline - Date.now());
}
