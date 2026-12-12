import { describe, expect, it } from 'vitest';

import { ChangeStream } from '../src/stream.js';

function streamResponse(chunks: string[]): Response {
  const encoder = new TextEncoder();
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      for (const chunk of chunks) controller.enqueue(encoder.encode(chunk));
      controller.close();
    },
  });
  return new Response(body);
}

function recordingHandlers(events: string[]) {
  return {
    onReady: () => events.push('ready'),
    onUpsert: (sid: string, version: { incarnation: number; version: number }) =>
      events.push(`upsert:${sid}:${version.incarnation}:${version.version}`),
    onDelete: (sid: string) => events.push(`delete:${sid}`),
    onFatal: (reason: string) => events.push(`fatal:${reason}`),
    onDisconnect: () => events.push('disconnect'),
  };
}

describe('ChangeStream', () => {
  it('parses ready / change / fatal frames in order', async () => {
    const events: string[] = [];
    const stream = new ChangeStream(
      async () =>
        streamResponse([
          'event: ready\ndata: {}\n\n',
          'event: change\ndata: {"op":"upsert","sid":"s1","version":3,"incarnation":2}\n\n',
          ': ping\n\n',
          'event: change\ndata: {"op":"delete","sid":"s2"}\n\n',
          'event: fatal\ndata: {"reason":"cid_deleted"}\n\n',
        ]),
      recordingHandlers(events),
    );

    await stream.connect();

    expect(events).toEqual([
      'ready',
      'upsert:s1:2:3',
      'delete:s2',
      'fatal:cid_deleted',
      'disconnect',
    ]);
  });

  it('reassembles frames split across chunk boundaries', async () => {
    const events: string[] = [];
    const stream = new ChangeStream(
      async () =>
        streamResponse([
          'event: chan',
          'ge\ndata: {"op":"up',
          'sert","sid":"s1","version":9,"incarnation":4}\n',
          '\n',
        ]),
      recordingHandlers(events),
    );

    await stream.connect();

    expect(events).toEqual(['upsert:s1:4:9', 'disconnect']);
  });

  it('treats an open failure as a disconnect', async () => {
    const events: string[] = [];
    const stream = new ChangeStream(async () => {
      throw new Error('network down');
    }, recordingHandlers(events));

    await stream.connect();

    expect(events).toEqual(['disconnect']);
  });
});
