// Bundles the bridge into the app's assets as two separate files:
//   - main.js  (target node18): socket protocol + legacy eufy-security-client (works on 32-bit & 64-bit)
//   - mega.js  (target node24): experimental @mega-yfue/eufy-sdk adapter (loaded only on 64-bit Node 24+)
// Usage: node build.mjs [outDir]
import { build } from "esbuild";
import { cpSync, mkdirSync, readFileSync, rmSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { createRequire } from "node:module";

const require = createRequire(import.meta.url);
const out = resolve(process.argv[2] || "dist");
rmSync(out, { recursive: true, force: true });
mkdirSync(out, { recursive: true });

// Plugin that replaces @mega-yfue/eufy-sdk's dynamic createRequire(import.meta.url)("protobufjs")
// with a static require("protobufjs") so esbuild bundles protobufjs cleanly into mega.js
// with no node_modules directory needed on Android.
const megaProtobufPlugin = {
    name: "mega-protobuf-static",
    setup(pluginBuild) {
        pluginBuild.onLoad({ filter: /@mega-yfue[\\/]eufy-sdk[\\/]dist[\\/]index\.js$/ }, (args) => {
            const contents = readFileSync(args.path, "utf8").replace(
                /return cached \?\?= requireFrom\("protobufjs"\);/,
                'return cached ??= require("protobufjs");'
            );
            return { contents, loader: "js" };
        });
    },
};

await build({
    entryPoints: ["src/main.js"],
    outfile: join(out, "main.js"),
    bundle: true,
    platform: "node",
    // 64-bit boxes run Node 24, 32-bit ones Node 18.
    target: "node18",
    format: "cjs",
    external: ["./mega.js"],
    minify: true,
    legalComments: "linked",
    logLevel: "warning",
});

// The legacy library loads these at run time from next to main.js.
const legacyLib = join(dirname(require.resolve("eufy-security-client/package.json")), "build");
cpSync(join(legacyLib, "push", "proto"), join(out, "proto"), { recursive: true });
cpSync(join(legacyLib, "mqtt", "proto"), join(out, "proto"), { recursive: true });
cpSync(join(legacyLib, "mqtt", "mqtt-eufy.crt"), join(out, "mqtt-eufy.crt"));

// Bundle the experimental Mega SDK separately so main.js stays Node 18 compatible.
await build({
    entryPoints: ["src/mega.js"],
    outfile: join(out, "mega.js"),
    bundle: true,
    platform: "node",
    target: "node24",
    format: "cjs",
    minify: true,
    legalComments: "linked",
    logLevel: "warning",
    plugins: [megaProtobufPlugin],
    banner: {
        js: 'const __megaMetaUrl = require("node:url").pathToFileURL(__filename).href;',
    },
    define: {
        "import.meta.url": "__megaMetaUrl",
    },
});

// @mega-yfue/eufy-sdk reads bundle-wires.generated.bin via new URL(..., import.meta.url) beside mega.js.
// Use a direct node_modules path because package.json is not listed in the SDK's exports map.
const megaWiresSrc = resolve("node_modules/@mega-yfue/eufy-sdk/dist/model/capabilities/bundle-wires.generated.bin");
cpSync(megaWiresSrc, join(out, "bundle-wires.generated.bin"));

console.log(`Bridge bundled (main.js + mega.js) to ${out}`);
