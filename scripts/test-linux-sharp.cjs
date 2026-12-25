/** Verify the actual packaged guest codecs. Run uploads on native Alpine and glibc runners. */
const assert = require("node:assert/strict");
const { createRequire } = require("node:module");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

const runtime = path.resolve(process.argv[2]);
const nm = path.join(runtime, "lib/node_modules");
const load = createRequire(path.join(runtime, "lib/package.json"));
const arch = { "arm64-v8a": "arm64", x86_64: "x64" }[process.argv[3]];
assert(arch, "unknown Android ABI");
const targets = ["linuxmusl-" + arch, "linux-" + arch];
const expected = load("./node_modules/sharp/package.json").optionalDependencies;
for (const target of targets) {
  for (const [prefix, pattern] of [
    ["sharp-", /\.node$/],
    ["sharp-libvips-", /^libvips-cpp\.so(\.|$)/],
  ]) {
    const name = "@img/" + prefix + target;
    const dir = path.join(nm, name);
    const pkg = load(path.join(dir, "package.json"));
    assert.equal(pkg.name, name);
    assert.equal(pkg.version, expected[name]);
    const lib = path.join(dir, "lib");
    const file = fs.readdirSync(lib).find(p => pattern.test(p));
    assert(file, name + " missing binary");
    const bin = fs.readFileSync(path.join(lib, file));
    assert.equal(bin.toString("latin1", 0, 4), "\x7fELF");
    assert.equal(bin.readUInt16LE(18), arch === "arm64" ? 183 : 62);
    console.log("verified", name, pkg.version, file);
  }
}

async function upload(target) {
  assert.equal(process.arch, arch);
  assert.equal(load("./node_modules/sharp/dist/libvips.cjs").runtimePlatformArch(), target);
  const sharp = load("sharp");
  const dsh = name => import(path.join(nm, "@deepseek-ai", name, "lib/index.js"));
  const { LocalAttachmentStore } = await dsh("dsh-attachment-local");
  const { FileUploads } = await dsh("dsh-client-file-upload");
  const { Context } = await dsh("cordis");
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "dsh-images-"));
  try {
    const attachments = new LocalAttachmentStore(new Context(), { dshHome: home });
    const agent = { id: "qa", session: { header: {} } };
    const uploader = Object.create(FileUploads.prototype, {
      ctx: { value: { agents: new Map([[agent.id, agent]]), attachments } },
      stagedFiles: { value: new Map() },
    });
    for (const format of ["png", "jpeg", "webp"]) {
      const image = await sharp({ create: { width: 5, height: 3, channels: 3, background: "#336633" } })
        .toFormat(format).toBuffer();
      const request = { name: "test." + format, mediaType: "image/" + format,
        sessionId: agent.id, data: [image.subarray(0, 16), image.subarray(16)] };
      const first = await uploader.uploadImageStream(request);
      const second = await uploader.uploadImageStream(request);
      assert.deepEqual([first.image.width, first.image.height], [5, 3]);
      assert.equal(uploader.resolve(agent, first.receiptId).attachment.attachmentId, first.image.attachmentId);
      assert.notEqual(second.receiptId, first.receiptId);
      assert.equal(second.image.attachmentId, first.image.attachmentId);
      console.log("PASS", target, format, "two uploads, receipts and deduplication");
    }
    const files = Object.keys(require.cache);
    assert(files.some(f => f.includes("@img/sharp-" + target + "/") && f.endsWith(".node")));
    assert(!files.some(f => f.includes("@img/sharp-wasm32/")));
  } finally {
    fs.rmSync(home, { recursive: true, force: true });
  }
}
if (process.argv[4] === "--upload") upload(process.argv[5] === "glibc" ? targets[1] : targets[0]).catch(err => { console.error(err); process.exitCode = 1; });
