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
			const choice = header?.config ?? agent.options;
			if (header?.adapterDefaults?.reasoningEffort === true ||
				choice?.provider !== target.provider || choice.model !== target.model ||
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
			/^DeepSeek Messages upload interrupted \((\d+) B\) before response headers\./.exec(failure.message)?.[1];
		const last = androidUploads.get(agent);
		if (upload && last?.id === retryId && last.retry === previousRetry &&
			last.turn === turn && last.step === step && last.bytes === upload) return next();
		if (upload) androidUploads.set(agent, { id: retryId, retry, turn, step, bytes: upload });
		else androidUploads.delete(agent);'''

PATCHES = {
    "dsh-compaction-basic": [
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
