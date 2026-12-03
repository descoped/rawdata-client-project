# @descoped/rawdata-client

The rawdata client for TypeScript and Node.js 22 or later: topics of raw data messages ordered by UUIDv7 id, with
binary content and per-topic metadata, on S3, Google Cloud Storage, a file system or PostgreSQL.

The client runs the [rawdata bridge](https://rdc.descoped.io/docs/modules/rawdata-bridge/), a Java process, on a runtime of
its own: npm installs the one for your platform (`@descoped/rawdata-client-runtime-<platform>`, an optional dependency) for
linux-x64, linux-arm64, darwin-arm64 and win32-x64. No Java to install. The package itself has no dependencies.

```ts
import { Client } from "@descoped/rawdata-client";

await using client = await Client.open("filesystem", {
  config: { "filesystem.storage-folder": "/var/lib/app/topics", "local-temp-folder": "/var/lib/app/buffer" },
});
const producer = await client.producer("events");
await producer.publish([{ position: "event-1", data: { payload: new TextEncoder().encode("hello") } }]);
await client.flush("events");

const consumer = await client.consumer("events");
for (const message of await consumer.receiveUpTo(100, 5000)) {
  console.log(message.id, message.position);
}
```

To choose the JDK and the providers, build a runtime with the bridge's `build-runtime` and set
`RAWDATA_BRIDGE_RUNTIME` to it. The documentation: https://rdc.descoped.io/docs/modules/rawdata-client-typescript/
