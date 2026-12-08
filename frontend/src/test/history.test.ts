import { describe, expect, it } from 'vitest';
import { bucketHistory } from '../lib/history';
import type { MetricValues } from '../api/types';

const sample = (iso: string, rt: number, score: number | null): MetricValues => ({
  cpuUsage: 10, memoryUsage: 20, responseTimeMs: rt, activeConnections: 1, errorRate: 0, aiScore: score, recordedAt: iso,
});

describe('bucketHistory', () => {
  it('aligns samples of the same poll cycle and keeps gaps for missing servers', () => {
    const rows = bucketHistory({
      websiteId: 'w',
      limit: 30,
      servers: [
        { serverId: 'a', serverName: 'Server-1', samples: [sample('2026-12-08T10:00:00Z', 80, 90), sample('2026-12-08T10:00:05Z', 85, 88)] },
        { serverId: 'b', serverName: 'Server-2', samples: [sample('2026-12-08T10:00:00.400Z', 300, 40)] },
      ],
    });
    expect(rows).toHaveLength(2);
    expect(rows[0]).toMatchObject({ 'a:rt': 80, 'a:score': 90, 'b:rt': 300, 'b:score': 40 });
    expect(rows[1]).toMatchObject({ 'a:rt': 85, 'a:score': 88 });
    expect(rows[1]['b:rt']).toBeUndefined();
  });

  it('never puts two samples of one server in the same bucket', () => {
    const rows = bucketHistory({
      websiteId: 'w',
      limit: 30,
      servers: [{ serverId: 'a', serverName: 'S', samples: [sample('2026-12-08T10:00:00Z', 1, 1), sample('2026-12-08T10:00:01Z', 2, 2)] }],
    });
    expect(rows.map((r) => r['a:rt'])).toEqual([1, 2]);
  });
});
