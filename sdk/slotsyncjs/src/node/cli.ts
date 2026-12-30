#!/usr/bin/env node
import { createNodeSlotSync } from './index.js';
import { openSystemBrowser } from './environment.js';

function usage(): void {
  console.log(`slotsync --gateway <url> --cid <cid> [--storage <dir>] <command> [args]

Commands:
  login                     Authorize through the system browser + loopback callback
  logout                    Revoke credentials and clear local state
  get <sid>                 Print a UTF-8 value (empty output when absent)
  put <sid> <value>         Write a UTF-8 value
  delete <sid>              Delete a slot
  list                      Print slot metadata as JSON
  subscribe <sid>           Print initial and subsequent values until Ctrl-C
  policy                    Print the cid policy as JSON

Options:
  --gateway <url>           Gateway origin (required)
  --cid <cid>               Client namespace (required)
  --storage <dir>           Persist credentials and cache; default is memory-only
  --client-id <id>          Pre-registered client; omit for RFC 7591 registration`);
}

function parse(argv: string[]) {
  const flags = new Map<string, string>();
  const positional: string[] = [];
  for (let index = 0; index < argv.length; index += 1) {
    const arg = argv[index];
    if (arg.startsWith('--')) {
      const value = argv[index + 1];
      if (!value || value.startsWith('--')) throw new Error(`Missing value for ${arg}`);
      flags.set(arg.slice(2), value);
      index += 1;
    } else {
      positional.push(arg);
    }
  }
  return { flags, positional };
}

async function main(): Promise<void> {
  const { flags, positional } = parse(process.argv.slice(2));
  const [command, ...args] = positional;
  if (!command || command === 'help') {
    usage();
    return;
  }
  const gatewayUrl = flags.get('gateway');
  const cid = flags.get('cid');
  if (!gatewayUrl || !cid) throw new Error('--gateway and --cid are required');

  const client = await createNodeSlotSync({
    gatewayUrl,
    cid,
    storage: flags.get('storage'),
    clientId: flags.get('client-id'),
    openBrowser: (url) => {
      console.error(`Open this URL to authorize:\n${url}`);
      openSystemBrowser(url);
    },
  });

  const shutdown = () => {
    client.close();
    process.exit(0);
  };
  process.once('SIGINT', shutdown);
  process.once('SIGTERM', shutdown);

  try {
    switch (command) {
      case 'login':
        await client.auth.login();
        console.log('Authenticated.');
        break;
      case 'logout':
        await client.auth.logout();
        console.log('Logged out.');
        break;
      case 'get': {
        const value = await client.get(args[0]);
        if (value) process.stdout.write(Buffer.from(value));
        break;
      }
      case 'put':
        await client.put(args[0], args[1] ?? '');
        break;
      case 'delete':
        await client.delete(args[0]);
        break;
      case 'list':
        console.log(JSON.stringify(await client.list(), null, 2));
        break;
      case 'policy':
        console.log(JSON.stringify(await client.policy.get(), null, 2));
        break;
      case 'subscribe': {
        client.subscribe(args[0], (value) => {
          console.log(value ? Buffer.from(value).toString('utf8') : '<deleted>');
        });
        // Keep the event loop alive for the process-lifetime subscription.
        setInterval(() => undefined, 2_147_483_647);
        break;
      }
      default:
        usage();
        throw new Error(`Unknown command: ${command}`);
    }
  } finally {
    if (command !== 'subscribe') client.close();
  }
}

main().catch((error: unknown) => {
  console.error(error instanceof Error ? error.message : error);
  process.exitCode = 1;
});
