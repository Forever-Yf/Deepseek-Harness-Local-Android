#!/usr/bin/env python3
"""Apply after patch-llm-deepseek-transport.py, before packaging the Android runtime."""

import json
from pathlib import Path
import sys

VERSION = "0.4.0-alpha.1"

# Use the explicit effort only on its own route. The header records resolved
# adapter defaults too, which must not override a new adapter configuration.
PURPOSE = '\t\tpurpose: "compaction",'
EFFORT = '''		...(() => {
			if (config.summarizationProvider.length > 0) return {};
			const header = agent.session.requestHeader();
			const choice = androidStepChoices.get(agent) ?? agent.model?.current?.() ??
				(header?.adapterDefaults?.reasoningEffort ? {} : header?.config ?? agent.options);
			if (choice?.provider !== target.provider || choice.model !== target.model ||
				!info.reasoning?.efforts?.some(e => e.id === choice.reasoningEffort)) return {};
			return { reasoningEffort: choice.reasoningEffort };
		})(),'''

# Upstream logs the partial output as an assistant/attempt before calling
# beforeResend. Keep that ordering and its recovery after durable progress.
# On failure surface only the typed error, never raw provider content.
UNRECOVERED = 'const unrecovered = cut ? "sending the request again unchanged" : "preserving the original request error";'
STOP_FAILED = '''if (cut) {
						signal.throwIfAborted();
						const detail = recoveryError instanceof LlmError ? " (" + recoveryError.code + ")" : "";
						throw new LlmError("Output token limit reached. Automatic compaction failed" + detail +
							". Stopped before sending the same request again. Check the model settings and try /compact.",
							"COMPACTION_FAILED", { cause: recoveryError });
					}
					const unrecovered = "preserving the original request error";'''
RESEND = 'beforeResend: async () => {\n\t\t\t\t\t\tawait recover();'
CHECK_PROGRESS = '''beforeResend: async () => {
						if (await recover()) return;
						signal.throwIfAborted();
						throw new LlmError("Output token limit reached. Automatic compaction left the history unchanged. " +
							"Try /compact or request a shorter reply.", "COMPACTION_FAILED");'''

POLICY = '\t\tretryPolicy: resolveRetryPolicy(config.retryPolicy, "llm-deepseek: retryPolicy")'
SIZE = '\t\t\t\treading.requestBodyBytes = Buffer.byteLength(extensions.payload);'
HEADERS = '\t\t\t\tconst identity = responseIdentity(response.headers);\n\t\t\t\treading.identity = identity;'
ABORT = '\t\t\t\tif (options.signal?.aborted) throw new LlmError("DeepSeek Messages request aborted", "ABORTED", facts);'

# A gateway 413 may have no JSON, or reset its response body. Dispatch to
# the existing overflow handler (including its progress and retry checks).
REJECTED = '''				if (response.status === 413) {
					response.body?.cancel().catch(() => {});
					throw new LlmError("DeepSeek Messages HTTP 413: request body " +
						formatBodyBytes(reading.requestBodyBytes) +
						" rejected as too large. Try /compact or reduce large attachments.",
						"CONTEXT_WINDOW_EXCEEDED", { status: 413, ...identity });
				}'''

# Do not infer a context overflow from a socket reset. On the default policy
# only, avoid repeatedly retransmitting the same large upload. The threshold
# is a retry heuristic, never a request size limit. No message body is saved.
INTERRUPTED = '''				if (!(error instanceof LlmError) && connection.androidDefaultRetry &&
					reading.awaitingHeaders && reading.requestBodyBytes >= 1024 * 1024 &&
					["ECONNRESET", "EPIPE", "UND_ERR_SOCKET"].includes(error?.cause?.code ?? error?.code)) {
					throw new LlmError("DeepSeek Messages upload interrupted (" + reading.requestBodyBytes +
						" B) before response headers. Check the connection or try /compact. " +
						transportDetail(error) + " · request body " + formatBodyBytes(reading.requestBodyBytes),
						"TRANSPORT", facts);
				}'''

# The upstream serialized failure schema has no upload metadata. Match only
# our anchored diagnostic and the immediately preceding retry of this chain.
# No change to the journal, projection schema, or other providers' errors.
LIFETIME = '\tconst lifetime = new AbortController();'
RETRY_ID = '\t\tconst retryId = previous?.retryId ?? brandString(randomUUID());'
RETRY_GUARD = r'''		const upload = policy.mode === "normal" && failure.code === "TRANSPORT" &&
			/^(?:DeepSeek Messages|Pi) upload interrupted \((\d+) B\) before response headers\./.exec(failure.message)?.[1];
		const last = androidUploads.get(agent);
		if (upload && last?.id === retryId && last.retry === previousRetry &&
			last.turn === turn && last.step === step && last.bytes === upload) return next();
		if (upload) androidUploads.set(agent, { id: retryId, retry, turn, step, bytes: upload });
		else androidUploads.delete(agent);'''

# Step preparation freezes its selection before other hooks may queue a new one.
# A manual summary reads AgentModel.current(), which omits adapter defaults.
STEP = 'async function summarizeWithLlm(ctx, config, input, agent, conversation, signal) {'
FREEZE = '''const androidStepChoices = new WeakMap();
async function androidWithChoice(agent, selection, run) {
	const prior = androidStepChoices.get(agent);
	androidStepChoices.set(agent, selection);
	try { return await run(); }
	finally {
		if (prior === undefined) androidStepChoices.delete(agent);
		else androidStepChoices.set(agent, prior);
	}
}
'''
PRESSURE = 'await this.compactIfNeeded(agent, "pressure", signal)'
SWITCH = 'await this.compactPressure(agent, switched, signal, true)'

# The Pi client exposes the final payload and response callbacks per invocation.
# Record size only for the default policy. Never classify a reset as overflow.
PI_POLICY = 'retryPolicy: resolveRetryPolicy(retryPolicy, `llm-pi-ai: provider "${provider}" retryPolicy`),'
PI_HEADER = '\t\t\t\t\tonResponse: (response) => {'
PI_PACKET = '''					...(profile.androidDefaultRetry ? { onPayload(body) {
						try { androidBytes = Buffer.byteLength(JSON.stringify(body)); }
						catch { androidBytes = 0; }
						lastResponse = undefined;
					} } : {}),'''
PI_YIELD = '\t\t\t\t\t\tyield result.value;'
PI_RETRY = r'''						const chunk = result.value;
						const failed = chunk.type === "finish" && chunk.reason?.failure;
						if (profile.androidDefaultRetry && androidBytes >= 1024 * 1024 &&
							lastResponse === undefined && failed?.code === "TRANSPORT" &&
							/\b(ECONNRESET|EPIPE|UND_ERR_SOCKET)\b/.test(failed.message)) {
							const message = "Pi upload interrupted (" + androidBytes + " B) before response headers. " + failed.message;
							yield { ...chunk, reason: { ...chunk.reason, failure: { ...failed, message } } };
						} else yield chunk;'''

# Android host and container mounts may have different absolute paths.
# Remember only working direct link: dependencies, never pnpm store internals.
LINKS = '''		const androidLinks = [];
		const fsLinks = await import("node:fs/promises");
		for (const [name, spec] of Object.entries(beforeDependencies)) {
			if (typeof spec !== "string" || !spec.startsWith("link:") ||
				!/^(@[a-z0-9_.-]+\\/)?[a-z0-9_-][a-z0-9_.-]*$/i.test(name)) continue;
			const path = join(dir, "node_modules", name);
			const target = await fsLinks.readlink(path).catch(() => undefined);
			if (target && existsSync(join(path, "package.json"))) androidLinks.push({ name, spec, path, target });
		}
		async function restoreAndroidLinks(deps) {
			for (const { name, spec, path, target } of androidLinks) {
				if (deps[name] !== spec || existsSync(join(path, "package.json"))) continue;
				const original = resolve(dirname(path), target);
				if (!existsSync(join(original, "package.json"))) throw new Error("Local plugin source is missing: " + name);
				const entry = await fsLinks.lstat(path).catch(error => {
					if (error.code !== "ENOENT") throw error;
				});
				if (entry && !entry.isSymbolicLink()) throw new Error("Cannot replace non-link plugin entry: " + name);
				await mkdir(dirname(path), { recursive: true });
				const temporary = path + ".restore-" + randomUUID();
				await fsLinks.symlink(target, temporary);
				try { await fsLinks.rename(temporary, path); }
				finally { await rm(temporary, { force: true }); }
			}
		}'''
BEFORE_LINK = '\t\tconst beforeDependencies = directDependencies(before);'
LINK_AFTER = '\t\t\t\tconst after = readProfileManifest("dsh", dir);'
LINK_FAIL = '\t\t\tif (exitCode === 0 && !control.stalled) {'
RESTORE_LINKS = '''			if (exitCode !== 0 || control.stalled) {
				await restore();
				await restoreAndroidLinks(beforeDependencies);
			}'''
REPAIR_LINK = '\t\t\t\t\tconst repaired = await repairing;'

PATCHES = {
    "dsh-llm-pi-ai": [
        (PI_POLICY, "androidDefaultRetry: retryPolicy === void 0,\n\t\t\t" + PI_POLICY),
        ("let lastResponse;", "let androidBytes = 0;\n\t\t\t\tlet lastResponse;"),
        (PI_HEADER, PI_PACKET + "\n" + PI_HEADER),
        (PI_YIELD, PI_RETRY),
    ],
    "dsh-plugin-manager": [
        (BEFORE_LINK, BEFORE_LINK + "\n" + LINKS),
        (LINK_AFTER, LINK_AFTER + "\n\t\t\t\ttry { await restoreAndroidLinks(directDependencies(after)); }\n\t\t\t\tcatch (err) { await restore(); await restoreAndroidLinks(beforeDependencies); throw err; }"),
        (LINK_FAIL, RESTORE_LINKS + "\n" + LINK_FAIL),
        (REPAIR_LINK, REPAIR_LINK + "\n\t\t\t\t\tawait restoreAndroidLinks(beforeDependencies);"),
    ],
    "dsh-compaction-basic": [
        (STEP, FREEZE + STEP),
        (SWITCH, "await androidWithChoice(agent, modelSelection, () => " + SWITCH[6:] + ")"),
        (PRESSURE, "await androidWithChoice(agent, modelSelection, () => " + PRESSURE[6:] + ")"),
        (PURPOSE, PURPOSE + "\n" + EFFORT),
        (UNRECOVERED, STOP_FAILED),
        (RESEND, CHECK_PROGRESS),
    ],
    "dsh-llm-deepseek": [
        (POLICY, "\t\tandroidDefaultRetry: config.retryPolicy === void 0,\n" + POLICY),
        (SIZE, SIZE + "\n\t\t\t\treading.awaitingHeaders = true;"),
        (HEADERS, "\t\t\t\treading.awaitingHeaders = false;\n" + HEADERS + "\n" + REJECTED),
        (ABORT, ABORT + "\n" + INTERRUPTED),
    ],
    "dsh-llm-retry": [
        (LIFETIME, "\tconst androidUploads = new WeakMap();\n" + LIFETIME),
        (RETRY_ID, RETRY_ID + "\n" + RETRY_GUARD),
    ],
}


def patch(root):
    pending = {}
    for name, edits in PATCHES.items():
        package = root / "lib/node_modules/@deepseek-ai" / name
        metadata = json.loads((package / "package.json").read_text(encoding="utf-8"))
        if (metadata.get("name"), metadata.get("version")) != ("@deepseek-ai/" + name, VERSION):
            raise SystemExit(f"Unexpected {name} package/version, expected {VERSION}")
        path = package / "lib/index.js"
        original = source = path.read_text(encoding="utf-8")
        for old, new in edits:
            if source.count(new) == 1 and source.count(old) == new.count(old):
                continue
            if source.count(old) != 1 or new in source:
                raise SystemExit(f"{name}: missing or ambiguous anchor {old.strip()!r}")
            source = source.replace(old, new, 1)
        if source != original:
            pending[path] = source
    # Validate all anchors before changing any package. Replace the entry
    # rather than overwriting the inode, since staging may use hard links.
    for path, source in pending.items():
        tmp = path.with_suffix(".android-chat.tmp")
        tmp.write_text(source, encoding="utf-8")
        tmp.replace(path)
    print(f"Android chat patch {VERSION} verified, updated {len(pending)} packages")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit(f"Usage: {sys.argv[0]} RUNTIME_ROOT")
    patch(Path(sys.argv[1]))
