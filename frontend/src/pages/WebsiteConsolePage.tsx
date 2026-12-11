import { useCallback, useMemo, useState } from 'react';
import { Link, useParams } from 'react-router-dom';
import { ApiError } from '../api/client';
import { api } from '../api/endpoints';
import type {
  CreateServerRequest,
  CreateTrafficEventRequest,
  PollCycleResult,
  RoutingStrategy,
  ServerLatestMetrics,
  TrafficEvent,
  UpdateWebsiteRequest,
} from '../api/types';
import { usePolling } from '../hooks/usePolling';
import { seriesColorMap } from '../lib/colors';
import { fmtTime, strategyLabel } from '../lib/format';
import { ActiveBadge, Button, Card, ErrorBanner, Spinner, Toggle } from '../components/ui';
import { ServerPoolTable } from '../components/console/ServerPoolTable';
import { AddServerForm } from '../components/console/AddServerForm';
import { TrafficPanel } from '../components/console/TrafficPanel';
import { HistoryCharts } from '../components/console/HistoryCharts';
import { AutoscalingPanel } from '../components/console/AutoscalingPanel';
import { RateLimitPanel } from '../components/console/RateLimitPanel';
import { useToast } from '../components/Toast';

const REFRESH_MS = 5_000;
const HISTORY_LIMIT = 30;

export function WebsiteConsolePage() {
  const { websiteId = '' } = useParams();

  const site = usePolling((signal) => api.getWebsite(websiteId, signal), 0, [websiteId]);
  const latest = usePolling((signal) => api.latestMetrics(websiteId, signal), REFRESH_MS, [websiteId]);
  const traffic = usePolling((signal) => api.traffic(websiteId, signal), REFRESH_MS, [websiteId]);
  const history = usePolling((signal) => api.metricHistory(websiteId, HISTORY_LIMIT, signal), REFRESH_MS, [websiteId]);
  const scaling = usePolling((signal) => api.autoscaling(websiteId, signal), REFRESH_MS, [websiteId]);
  const timeline = usePolling((signal) => api.scalingEvents(websiteId, 30, signal), REFRESH_MS, [websiteId]);
  const surgeEvents = usePolling((signal) => api.trafficEvents(websiteId, signal), REFRESH_MS * 6, [websiteId]);

  const [saving, setSaving] = useState<'strategy' | 'active' | null>(null);
  const [polling, setPolling] = useState(false);
  const [lastCycle, setLastCycle] = useState<PollCycleResult | null>(null);
  const [error, setError] = useState<string | null>(null);
  const toast = useToast();

  const servers = useMemo(() => latest.data?.servers ?? [], [latest.data]);
  const colors = useMemo(() => seriesColorMap(servers), [servers]);

  const refreshAll = useCallback(async () => {
    await Promise.all([latest.refresh(), traffic.refresh(), history.refresh(), site.refresh(), scaling.refresh(), timeline.refresh()]);
  }, [latest, traffic, history, site, scaling, timeline]);

  async function update(req: UpdateWebsiteRequest, which: 'strategy' | 'active') {
    setSaving(which);
    setError(null);
    try {
      site.setData(await api.updateWebsite(websiteId, req));
      void latest.refresh();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setSaving(null);
    }
  }

  async function pollNow() {
    setPolling(true);
    setError(null);
    try {
      const res = await api.pollNow(websiteId);
      latest.setData(res.latest);
      setLastCycle(res.cycle);
      void Promise.all([traffic.refresh(), history.refresh(), site.refresh()]);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setPolling(false);
    }
  }

  async function addServer(req: CreateServerRequest) {
    const added = await api.addServer(websiteId, req);
    toast.show(
      'success',
      `${added.serverName} added to the pool`,
      servers.length === 0
        ? 'Traffic starts flowing to it now. Its first health check and AI score arrive within 5 s.'
        : 'Its first health check and AI score arrive within 5 s.',
    );
    await refreshAll();
  }

  async function removeServer(s: ServerLatestMetrics) {
    setError(null);
    try {
      await api.removeServer(websiteId, s.serverId);
      if (servers.length <= 1) {
        toast.show('warning', `${s.serverName} removed: the pool is now empty`, 'Requests for this website get 503 until you add a server.');
      } else {
        toast.show('info', `${s.serverName} removed`, 'It no longer receives traffic.');
      }
      await refreshAll();
    } catch (e) {
      toast.show('error', `Could not remove ${s.serverName}`, (e as Error).message);
    }
  }

  async function updateRateLimits(req: UpdateWebsiteRequest) {
    site.setData(await api.updateWebsite(websiteId, req));
    toast.show('success', 'Rate limits saved', 'They apply to the next request; over-limit requests get HTTP 429.');
  }

  async function updateAutoscaling(req: UpdateWebsiteRequest) {
    site.setData(await api.updateWebsite(websiteId, req));
    void scaling.refresh();
    if (req.autoscalingEnabled !== undefined) {
      toast.show(
        'info',
        req.autoscalingEnabled ? 'AI autoscaling is on' : 'AI autoscaling is off',
        req.autoscalingEnabled
          ? 'The pool is re-evaluated every poll cycle (about 5 s).'
          : 'The pool stays as it is now. Paused servers stay paused until you wake them.',
      );
    }
  }

  async function pauseServer(s: ServerLatestMetrics) {
    try {
      await api.pauseServer(websiteId, s.serverId);
      toast.show('info', `${s.serverName} paused`, 'It finished its in-flight requests and no longer receives traffic.');
      await refreshAll();
    } catch (e) {
      toast.show('error', `Could not pause ${s.serverName}`, (e as Error).message);
    }
  }

  async function wakeServer(s: ServerLatestMetrics) {
    try {
      const r = await api.wakeServer(websiteId, s.serverId);
      if (r.status === 'HEALTHY') {
        toast.show('success', `${s.serverName} is back in the pool`, 'It passed its health check and takes traffic now.');
      } else {
        toast.show('warning', `${s.serverName} woke up unhealthy`, 'Its health check failed; it rejoins as soon as it recovers.');
      }
      await refreshAll();
    } catch (e) {
      toast.show('error', `Could not wake ${s.serverName}`, (e as Error).message);
    }
  }

  async function createSurgeEvent(req: CreateTrafficEventRequest) {
    await api.createTrafficEvent(websiteId, req);
    toast.show('success', `${req.eventName} scheduled`, 'Paused servers will be woken before it starts.');
    await surgeEvents.refresh();
  }

  async function deleteSurgeEvent(e: TrafficEvent) {
    try {
      await api.deleteTrafficEvent(websiteId, e.id);
      await surgeEvents.refresh();
    } catch (err) {
      toast.show('error', `Could not delete ${e.eventName}`, (err as Error).message);
    }
  }

  if (site.error instanceof ApiError && site.error.status === 404) {
    return (
      <div className="py-16 text-center">
        <h1 className="text-lg font-semibold text-slate-900">Website not found</h1>
        <p className="mt-1 text-sm text-slate-500">It may have been deleted, or it belongs to another account.</p>
        <Link to="/dashboard" className="mt-4 inline-block text-sm font-medium text-blue-600 hover:text-blue-700">
          ← Back to my websites
        </Link>
      </div>
    );
  }

  const w = site.data;
  if (!w) {
    return site.error ? (
      <div className="space-y-4 py-10">
        <ErrorBanner message={site.error.message} />
        <Button variant="secondary" onClick={() => void site.refresh()}>
          Try again
        </Button>
      </div>
    ) : (
      <div className="flex items-center gap-2 py-16 text-sm text-slate-500">
        <Spinner /> Loading website…
      </div>
    );
  }

  const nextName = `Server-${(w.serverCount ?? servers.length) + 1}`;

  return (
    <div className="space-y-6">
      <div>
        <Link to="/dashboard" className="text-sm text-slate-500 hover:text-slate-800">
          ← My websites
        </Link>
        <div className="mt-2 flex flex-wrap items-start justify-between gap-4">
          <div>
            <div className="flex items-center gap-3">
              <h1 className="text-2xl font-semibold text-slate-900">{w.name}</h1>
              <ActiveBadge active={w.isActive} />
            </div>
            <p className="mt-1 font-mono text-sm text-slate-500">{w.domainHost}</p>
          </div>

          <div className="flex flex-wrap items-center gap-4">
            <StrategySwitch value={w.routingStrategy} disabled={saving !== null} onChange={(routingStrategy) => update({ routingStrategy }, 'strategy')} />
            <label className="flex items-center gap-2 text-sm text-slate-700">
              <Toggle label="Website active" checked={w.isActive} disabled={saving !== null} onChange={(isActive) => update({ isActive }, 'active')} />
              {w.isActive ? 'Active' : 'Paused'}
            </label>
            <Button onClick={pollNow} busy={polling}>
              {polling ? 'Polling…' : 'Poll & rescore now'}
            </Button>
          </div>
        </div>
        {lastCycle && (
          <p className="mt-3 text-xs text-slate-500" role="status">
            Polled {lastCycle.serversPolled} server(s) at {fmtTime(lastCycle.startedAt)} in {lastCycle.durationMs} ms: {lastCycle.healthy} healthy,{' '}
            {lastCycle.degraded} degraded, {lastCycle.unavailable} unavailable
            {lastCycle.scoringSource && ` · scored by ${lastCycle.modelVersion ?? lastCycle.scoringSource}`}.
          </p>
        )}
      </div>

      {error && <ErrorBanner message={error} onDismiss={() => setError(null)} />}
      {latest.data && <PoolHealthNotice servers={servers} domainHost={w.domainHost} active={w.isActive} />}
      {!w.isActive && (
        <div className="rounded-md bg-yellow-50 px-4 py-3 text-sm text-yellow-800 ring-1 ring-yellow-200">
          This website is paused: requests for <span className="font-mono">{w.domainHost}</span> get 404 and the scheduled poller skips it. “Poll &amp; rescore now” still works.
        </div>
      )}

      <Card
        title="Server pool"
        actions={
          <span className="flex items-center gap-1.5 text-xs text-slate-500">
            <span className="relative flex h-2 w-2" aria-hidden="true">
              <span className="absolute inline-flex h-full w-full animate-ping rounded-full bg-green-400 opacity-60" />
              <span className="relative inline-flex h-2 w-2 rounded-full bg-green-500" />
            </span>
            Live · refreshes every 5 s
            {latest.error && <span className="text-red-600"> · {latest.error.message}</span>}
          </span>
        }
      >
        {latest.data ? (
          <ServerPoolTable
            servers={servers}
            colors={colors}
            onRemove={removeServer}
            onPause={pauseServer}
            onWake={wakeServer}
            domainHost={w.domainHost}
          />
        ) : (
          <div className="flex items-center gap-2 py-6 text-sm text-slate-500">
            <Spinner /> Loading servers…
          </div>
        )}
      </Card>

      <Card
        title="AI Autoscaling & Seasonal Events"
        actions={scaling.error ? <span className="text-xs text-red-600">{scaling.error.message}</span> : undefined}
      >
        <AutoscalingPanel
          website={w}
          status={scaling.data}
          events={surgeEvents.data}
          timeline={timeline.data}
          onUpdate={updateAutoscaling}
          onCreateEvent={createSurgeEvent}
          onDeleteEvent={deleteSurgeEvent}
        />
      </Card>

      <Card title="Rate limiting">
        <RateLimitPanel website={w} onUpdate={updateRateLimits} />
      </Card>

      <Card title="Add backend server">
        <AddServerForm onAdd={addServer} suggestedName={nextName} />
      </Card>

      <div className="grid gap-6 xl:grid-cols-5">
        <Card title="Traffic distribution" className="xl:col-span-2">
          {traffic.data ? <TrafficPanel traffic={traffic.data} colors={colors} /> : <Loading error={traffic.error} />}
        </Card>
        <Card title={`Latency & AI score history (last ${HISTORY_LIMIT} samples per server)`} className="xl:col-span-3">
          {history.data ? <HistoryCharts history={history.data} colors={colors} /> : <Loading error={history.error} />}
        </Card>
      </div>
    </div>
  );
}

/** Warns when visitors would get 503: an empty pool, or a pool where no server is routable. */
export function PoolHealthNotice({ servers, domainHost, active }: { servers: ServerLatestMetrics[]; domainHost: string; active: boolean }) {
  if (!active) return null;
  if (servers.length === 0) {
    return (
      <div role="status" className="rounded-md bg-amber-50 px-4 py-3 text-sm text-amber-900 ring-1 ring-amber-200">
        <p className="font-semibold">This website has no backend servers yet</p>
        <p className="mt-0.5">
          Requests for <span className="font-mono">{domainHost}</span> are answered with <span className="font-mono">503 Service Unavailable</span> until you
          add at least one server below.
        </p>
      </div>
    );
  }
  const routable = servers.filter((s) => s.status === 'HEALTHY' || s.status === 'DEGRADED').length;
  const paused = servers.filter((s) => s.status === 'PAUSED' || s.status === 'DRAINING').length;
  if (routable === 0 && paused > 0) {
    return (
      <div role="alert" className="rounded-md bg-red-50 px-4 py-3 text-sm text-red-800 ring-1 ring-red-200">
        <p className="font-semibold">No server can take traffic right now</p>
        <p className="mt-0.5">
          {paused} server(s) are paused and the rest are down, so visitors get <span className="font-mono">503</span>. Wake a paused server below.
        </p>
      </div>
    );
  }
  if (routable === 0) {
    return (
      <div role="alert" className="rounded-md bg-red-50 px-4 py-3 text-sm text-red-800 ring-1 ring-red-200">
        <p className="font-semibold">No server can take traffic right now</p>
        <p className="mt-0.5">
          All {servers.length} server(s) are down or have an open circuit, so visitors get <span className="font-mono">503</span>. SmartLB-AI keeps
          health-checking them every 5 s and routes again as soon as one recovers.
        </p>
      </div>
    );
  }
  return null;
}

function Loading({ error }: { error: Error | null }) {
  return error ? (
    <ErrorBanner message={error.message} />
  ) : (
    <div className="flex items-center gap-2 py-6 text-sm text-slate-500">
      <Spinner /> Loading…
    </div>
  );
}

function StrategySwitch({ value, onChange, disabled }: { value: RoutingStrategy; onChange: (v: RoutingStrategy) => void; disabled?: boolean }) {
  return (
    <div role="radiogroup" aria-label="Routing strategy" className="inline-flex rounded-md bg-slate-100 p-0.5 ring-1 ring-slate-200">
      {(['AI_WEIGHTED', 'ROUND_ROBIN'] as const).map((s) => (
        <button
          key={s}
          role="radio"
          aria-checked={value === s}
          disabled={disabled}
          onClick={() => value !== s && onChange(s)}
          className={`rounded px-3 py-1.5 text-sm font-medium transition-colors disabled:cursor-not-allowed ${
            value === s ? 'bg-white text-slate-900 shadow-xs ring-1 ring-slate-200' : 'text-slate-600 hover:text-slate-900'
          }`}
        >
          {strategyLabel(s)}
        </button>
      ))}
    </div>
  );
}
