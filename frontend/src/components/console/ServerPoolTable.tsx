import { useState } from 'react';
import type { ServerLatestMetrics } from '../../api/types';
import { fmtErrorRate, fmtInt, fmtMs, fmtPercent, fmtTime } from '../../lib/format';
import { Button, Modal, ScoreBar, StatusBadge } from '../ui';

interface Props {
  servers: ServerLatestMetrics[];
  colors: Map<string, string>;
  onRemove: (server: ServerLatestMetrics) => Promise<void>;
  /** Manual autoscaling overrides; the buttons are hidden when not given. */
  onPause?: (server: ServerLatestMetrics) => Promise<void>;
  onWake?: (server: ServerLatestMetrics) => Promise<void>;
  domainHost?: string;
}

export function ServerPoolTable({ servers, colors, onRemove, onPause, onWake, domainHost }: Props) {
  const [removing, setRemoving] = useState<ServerLatestMetrics | null>(null);
  const [busy, setBusy] = useState(false);
  const [lifecycleBusy, setLifecycleBusy] = useState<string | null>(null);

  async function lifecycle(s: ServerLatestMetrics, fn: (s: ServerLatestMetrics) => Promise<void>) {
    setLifecycleBusy(s.serverId);
    try {
      await fn(s);
    } finally {
      setLifecycleBusy(null);
    }
  }

  if (servers.length === 0) {
    return (
      <div className="py-8 text-center">
        <div aria-hidden="true" className="mx-auto flex h-10 w-10 items-center justify-center rounded-full bg-slate-100 text-lg text-slate-400">
          ⇄
        </div>
        <p className="mt-3 text-sm font-medium text-slate-800">No backend servers in this pool</p>
        <p className="mx-auto mt-1 max-w-md text-sm text-slate-500">
          Add a server below with its base URL (for example <span className="font-mono">http://127.0.0.1:9001</span>). SmartLB-AI health-checks it,
          scores it every 5 s and starts routing{domainHost ? <> <span className="font-mono">{domainHost}</span></> : ''} traffic to it.
        </p>
      </div>
    );
  }

  async function confirm() {
    if (!removing) return;
    setBusy(true);
    try {
      await onRemove(removing);
    } finally {
      setBusy(false);
      setRemoving(null);
    }
  }

  return (
    <>
      <div className="-m-5 overflow-x-auto">
        <table className="min-w-full divide-y divide-slate-200 text-sm">
          <thead className="bg-slate-50 text-left text-xs font-medium uppercase tracking-wide text-slate-500">
            <tr>
              <th className="px-4 py-3">Server</th>
              <th className="px-4 py-3">Status</th>
              <th className="px-4 py-3">AI score</th>
              <th className="px-4 py-3 text-right">CPU</th>
              <th className="px-4 py-3 text-right">Memory</th>
              <th className="px-4 py-3 text-right">Response</th>
              <th className="px-4 py-3 text-right">Error rate</th>
              <th className="px-4 py-3 text-right" title="Consecutive failures">Failures</th>
              <th className="px-4 py-3 text-right">
                <span className="sr-only">Actions</span>
              </th>
            </tr>
          </thead>
          <tbody className="divide-y divide-slate-100">
            {servers.map((s) => {
              const m = s.metrics;
              const unavailable = s.status === 'DOWN' || s.status === 'CIRCUIT_OPEN';
              const parked = s.status === 'PAUSED' || s.status === 'DRAINING';
              const rowClass = unavailable ? 'bg-red-50/40' : parked ? 'bg-slate-50/80 text-slate-500' : 'hover:bg-slate-50';
              return (
                <tr key={s.serverId} className={rowClass} data-status={s.status}>
                  <td className="px-4 py-3">
                    <div className="flex items-center gap-2">
                      <span className="h-2.5 w-2.5 shrink-0 rounded-full" style={{ background: colors.get(s.serverId) }} aria-hidden="true" />
                      <div>
                        <div className="font-medium text-slate-900">{s.serverName}</div>
                        <div className="font-mono text-xs text-slate-500">{s.baseUrl}</div>
                      </div>
                    </div>
                  </td>
                  <td className="px-4 py-3">
                    <StatusBadge status={s.status} />
                    <div className="mt-1 text-[0.7rem] text-slate-400" title="Last health check">
                      {parked
                        ? s.status === 'PAUSED'
                          ? 'standby · not routed or probed'
                          : 'finishing in-flight requests'
                        : s.lastCheckedAt
                          ? `checked ${fmtTime(s.lastCheckedAt)}`
                          : 'not checked yet'}
                    </div>
                  </td>
                  <td className="px-4 py-3">
                    <ScoreBar score={s.aiScore} />
                  </td>
                  <td className="px-4 py-3 text-right tabular-nums">{fmtPercent(m?.cpuUsage)}</td>
                  <td className="px-4 py-3 text-right tabular-nums">{fmtPercent(m?.memoryUsage)}</td>
                  <td className="px-4 py-3 text-right tabular-nums">{fmtMs(m?.responseTimeMs)}</td>
                  <td className="px-4 py-3 text-right tabular-nums">{fmtErrorRate(m?.errorRate)}</td>
                  <td className={`px-4 py-3 text-right tabular-nums ${s.consecutiveFailures > 0 ? 'font-semibold text-red-700' : 'text-slate-700'}`}>
                    {fmtInt(s.consecutiveFailures)}
                  </td>
                  <td className="px-4 py-3 text-right">
                    <div className="flex justify-end gap-2">
                      {onWake && s.status === 'PAUSED' && (
                        <Button
                          variant="secondary"
                          className="px-2.5 py-1.5 text-xs"
                          busy={lifecycleBusy === s.serverId}
                          onClick={() => lifecycle(s, onWake)}
                          aria-label={`Wake ${s.serverName}`}
                        >
                          Wake
                        </Button>
                      )}
                      {onPause && s.status !== 'PAUSED' && s.status !== 'DRAINING' && (
                        <Button
                          variant="secondary"
                          className="px-2.5 py-1.5 text-xs"
                          busy={lifecycleBusy === s.serverId}
                          onClick={() => lifecycle(s, onPause)}
                          aria-label={`Pause ${s.serverName}`}
                        >
                          Pause
                        </Button>
                      )}
                      <Button variant="danger" className="px-2.5 py-1.5 text-xs" onClick={() => setRemoving(s)}>
                        Remove
                      </Button>
                    </div>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      <Modal title="Remove backend server?" open={removing !== null} onClose={() => setRemoving(null)}>
        <p className="text-sm text-slate-600">
          <span className="font-medium text-slate-900">{removing?.serverName}</span> ({removing?.baseUrl}) will stop receiving traffic, and its metric
          history will be deleted.
        </p>
        <div className="mt-5 flex justify-end gap-2">
          <Button variant="secondary" onClick={() => setRemoving(null)}>
            Cancel
          </Button>
          <Button variant="danger" busy={busy} onClick={confirm}>
            Remove server
          </Button>
        </div>
      </Modal>
    </>
  );
}
