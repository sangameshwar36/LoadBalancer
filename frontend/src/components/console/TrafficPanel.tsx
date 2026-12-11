import { Bar, BarChart, CartesianGrid, Cell, ResponsiveContainer, Tooltip, XAxis, YAxis } from 'recharts';
import type { WebsiteTraffic } from '../../api/types';
import { fmtDateTime, fmtInt } from '../../lib/format';
import { StatTile } from '../ui';

const AXIS = { fontSize: 12, fill: '#64748b' };

export function TrafficPanel({ traffic, colors }: { traffic: WebsiteTraffic; colors: Map<string, string> }) {
  const retryPct = traffic.totalRequests ? (traffic.retriedRequests / traffic.totalRequests) * 100 : 0;
  const rows = traffic.servers.map((s) => ({ ...s, label: s.serverName }));
  const height = Math.max(120, rows.length * 44 + 40);

  return (
    <div className="space-y-5">
      <div className="grid grid-cols-2 gap-3">
        <StatTile label="Total requests" value={fmtInt(traffic.totalRequests)} sub={traffic.since ? `since ${fmtDateTime(traffic.since)}` : 'no traffic yet'} />
        <StatTile label="Retried requests" value={fmtInt(traffic.retriedRequests)} sub={`${retryPct.toFixed(1)}% of requests failed over`} />
        <StatTile label="Successful (< 500)" value={fmtInt(traffic.successfulResponses)} />
        <StatTile label="Failed (≥ 500)" value={fmtInt(traffic.failedResponses)} />
        <StatTile label="Accepted" value={fmtInt(traffic.acceptedRequests ?? traffic.totalRequests)} sub="let through the rate limiter" />
        <StatTile label="Rate limited (429)" value={fmtInt(traffic.rejectedRateLimited ?? 0)} sub="refused by the gateway, never forwarded" />
      </div>

      <div>
        <h3 className="mb-2 text-xs font-medium uppercase tracking-wide text-slate-500">Traffic share by server</h3>
        {rows.length === 0 ? (
          <p className="py-6 text-center text-sm text-slate-500">No servers in this pool yet. The traffic share per server appears here once you add one.</p>
        ) : (
          <div style={{ height }} aria-label="Traffic share by server" role="img">
            <ResponsiveContainer width="100%" height="100%">
              <BarChart data={rows} layout="vertical" margin={{ top: 4, right: 56, bottom: 4, left: 8 }} barCategoryGap={10}>
                <CartesianGrid horizontal={false} stroke="#e2e8f0" />
                <XAxis type="number" domain={[0, 100]} tickFormatter={(v) => `${v}%`} tick={AXIS} axisLine={false} tickLine={false} />
                <YAxis type="category" dataKey="label" width={96} tick={AXIS} axisLine={false} tickLine={false} />
                <Tooltip cursor={{ fill: '#f1f5f9' }} content={<ShareTooltip />} />
                <Bar
                  dataKey="percentage"
                  radius={[0, 4, 4, 0]}
                  isAnimationActive={false}
                  label={{ position: 'right', formatter: (v: unknown) => `${Number(v).toFixed(1)}%`, fontSize: 12, fill: '#334155' }}
                >
                  {rows.map((r) => (
                    <Cell key={r.serverId} fill={colors.get(r.serverId) ?? '#94a3b8'} />
                  ))}
                </Bar>
              </BarChart>
            </ResponsiveContainer>
          </div>
        )}
        <p className="mt-2 text-xs text-slate-500">
          Share of {fmtInt(traffic.totalRoutedAttempts)} forward attempts (a retried request counts on both servers). Counters reset when the gateway restarts.
        </p>
      </div>
    </div>
  );
}

interface ShareTooltipProps {
  active?: boolean;
  payload?: { payload: WebsiteTraffic['servers'][number] }[];
}

function ShareTooltip({ active, payload }: ShareTooltipProps) {
  if (!active || !payload?.length) return null;
  const s = payload[0].payload;
  return (
    <div className="rounded-md bg-white px-3 py-2 text-xs shadow-lg ring-1 ring-slate-200">
      <div className="font-semibold text-slate-900">{s.serverName}</div>
      <div className="mt-1 text-slate-600">
        {s.percentage.toFixed(2)}% · {fmtInt(s.routedRequests)} routed · {fmtInt(s.failedAttempts)} failed
      </div>
      <div className="text-slate-600">AI score {s.aiScore.toFixed(1)}</div>
    </div>
  );
}
