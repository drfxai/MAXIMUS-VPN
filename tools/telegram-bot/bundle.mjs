// Builds one self-contained file for the Cloudflare dashboard editor (which takes a single worker.js):
//   node tools/telegram-bot/bundle.mjs [out.js]     (default: dist/worker.single.js)
// worker.js imports vip-guard.js; here the guard is wrapped in a function scope so its private helpers
// cannot clash with worker.js names, and only its exports are brought in.
import { readFileSync, writeFileSync, mkdirSync } from "node:fs";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = dirname(fileURLToPath(import.meta.url));
export function bundle() {
  const guard = readFileSync(resolve(here, "vip-guard.js"), "utf8");
  const worker = readFileSync(resolve(here, "worker.js"), "utf8");
  const names = [...guard.matchAll(/^export (?:async )?(?:function|const) ([A-Za-z0-9_]+)/gm)].map((m) => m[1]);
  const body = guard.replace(/^export (?=(?:async )?(?:function|const) )/gm, "");
  const importBlock = /^import \{[^}]*\} from "\.\/vip-guard\.js";\n/m;
  if (!importBlock.test(worker)) throw new Error("worker.js no longer imports ./vip-guard.js the expected way");
  const imported = worker.match(importBlock)[0].replace(/^import \{|\} from .*$/gs, "").split(",").map((s) => s.trim()).filter(Boolean);
  for (const n of imported) if (!names.includes(n)) throw new Error("vip-guard.js does not export " + n);
  const inlined = `// ---- vip-guard.js (inlined by bundle.mjs)\nconst __vipGuard = (() => {\n${body}\nreturn { ${names.join(", ")} };\n})();\nconst { ${imported.join(", ")} } = __vipGuard;\n`;
  return worker.replace(importBlock, inlined);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const out = resolve(process.argv[2] || resolve(here, "dist/worker.single.js"));
  mkdirSync(dirname(out), { recursive: true });
  writeFileSync(out, bundle());
  console.log("wrote " + out);
}
