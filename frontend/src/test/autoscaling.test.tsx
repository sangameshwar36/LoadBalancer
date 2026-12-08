import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import type { AutoscalingDecision, AutoscalingStatus, ScalingEvent, ServerLatestMetrics, TrafficEvent, WebsiteDetail } from '../api/types';
import { AutoscalingPanel } from '../components/console/AutoscalingPanel';
import { ServerPoolTable } from '../components/console/ServerPoolTable';
import { StatusBadge } from '../components/ui';
import { reasonLabel, satPct } from '../lib/autoscaling';

const site: WebsiteDetail = {
  id: 'w1',
  name: 'sample_clg',
  domainHost: 'sample-clg.local',
  routingStrategy: 'AI_WEIGHTED',
  isActive: true,
  serverCount: 5,
  healthyServerCount: 3,
  autoscalingEnabled: true,
  minActiveServers: 3,
  maxActiveServers: 5,
  cooldownSeconds: 25,
  servers: [],
  createdAt: '2026-12-08T10:00:00Z',
  updatedAt: '2026-12-08T10:00:00Z',
};

function decision(over: Partial<AutoscalingDecision> = {}): AutoscalingDecision {
  return {
    evaluatedAt: '2026-12-08T10:15:30Z',
    source: 'ML_ENGINE',
    modelVersion: 'saturation-matrix-holt-1.0',
    action: 'HOLD',
    reason: 'STABLE',
    explanation: 'Pool is between its linear regime and the knee.',
    currentSaturation: 0.34,
    predictedSaturation: 0.61,
    currentRps: 120,
    predictedRps: 142.5,
    confidence: 0.88,
    activeServers: 3,
    desiredActiveServers: 3,
    latencyElasticity: 0.4,
    kneeSaturation: 0.5,
    comfortSaturation: 0.2,
    activeEvent: null,
    targetServerIds: [],
    targetServerNames: [],
    outcome: 'NO_ACTION',
    servers: [],
    ...over,
  };
}

function status(over: Partial<AutoscalingStatus> = {}): AutoscalingStatus {
  return {
    websiteId: 'w1',
    autoscalingEnabled: true,
    minActiveServers: 3,
    maxActiveServers: 5,
    cooldownSeconds: 25,
    activeServers: 3,
    drainingServers: 0,
    pausedServers: 2,
    unavailableServers: 0,
    lastActionAt: null,
    cooldownRemainingSeconds: 0,
    rpsHistory: [],
    lastDecision: decision(),
    ...over,
  };
}

const timeline: ScalingEvent[] = [
  {
    id: 2, timestamp: '2026-12-08T10:15:00Z', action: 'SCALE_UP', trigger: 'AUTOSCALER', serverId: 's4', serverName: 'Server-4',
    resultingStatus: 'HEALTHY', currentSaturation: 0.58, predictedSaturation: 0.72, predictedRps: 160, confidence: 0.9,
    reason: 'SATURATION_KNEE_SCALE_UP', explanation: null, modelVersion: 'x',
  },
  {
    id: 1, timestamp: '2026-12-08T10:10:00Z', action: 'SCALE_DOWN', trigger: 'AUTOSCALER', serverId: 's5', serverName: 'Server-5',
    resultingStatus: 'PAUSED', currentSaturation: 0.11, predictedSaturation: 0.1, predictedRps: 4, confidence: 0.9,
    reason: 'EXCESS_CAPACITY_SCALE_DOWN', explanation: null, modelVersion: 'x',
  },
];

const sale: TrafficEvent = {
  id: 'e1', websiteId: 'w1', eventName: 'Seasonal Sale', startTime: '2026-12-24T10:00:00Z', endTime: '2026-12-24T18:00:00Z',
  preWarmMinutes: 15, targetMinServers: 5, expectedTrafficMultiplier: 3, phase: 'SCHEDULED', createdAt: '2026-12-08T10:00:00Z',
};

function renderPanel(props: Partial<Parameters<typeof AutoscalingPanel>[0]> = {}) {
  const handlers = {
    onUpdate: vi.fn().mockResolvedValue(undefined),
    onCreateEvent: vi.fn().mockResolvedValue(undefined),
    onDeleteEvent: vi.fn().mockResolvedValue(undefined),
  };
  render(<AutoscalingPanel website={site} status={status()} events={[sale]} timeline={timeline} {...handlers} {...props} />);
  return handlers;
}

describe('AutoscalingPanel', () => {
  it('shows live current / predicted saturation and the RPS forecast', () => {
    renderPanel();
    expect(screen.getByText('Current saturation').parentElement).toHaveTextContent('34%');
    expect(screen.getByText('Predicted saturation').parentElement).toHaveTextContent('61%');
    expect(screen.getByText('Predicted saturation').parentElement).toHaveTextContent('knee zone');
    expect(screen.getByText('Forecasted RPS').parentElement).toHaveTextContent('143');
    expect(screen.getByText('Active servers').parentElement).toHaveTextContent('2 paused');
    expect(screen.getByRole('status', { name: 'Latest autoscaling decision' })).toHaveTextContent('Stable');
  });

  it('toggles autoscaling and saves min / max limits', async () => {
    const h = renderPanel();
    fireEvent.click(screen.getByRole('switch', { name: 'AI autoscaling' }));
    expect(h.onUpdate).toHaveBeenCalledWith({ autoscalingEnabled: false });

    const save = screen.getByRole('button', { name: 'Save limits' });
    expect(save).toBeDisabled();
    fireEvent.change(screen.getByLabelText('Min active'), { target: { value: '2' } });
    fireEvent.change(screen.getByLabelText('Max active'), { target: { value: '4' } });
    await waitFor(() => expect(save).toBeEnabled());
    fireEvent.click(save);
    await waitFor(() => expect(h.onUpdate).toHaveBeenLastCalledWith({ minActiveServers: 2, maxActiveServers: 4, cooldownSeconds: 25 }));

    fireEvent.change(screen.getByLabelText('Min active'), { target: { value: '6' } });
    expect(screen.getByRole('button', { name: 'Save limits' })).toBeDisabled();
    expect(screen.getByText(/1 ≤ min ≤ max ≤ 256/)).toBeInTheDocument();
  });

  it('explains that the pool is static while autoscaling is off', () => {
    renderPanel({ website: { ...site, autoscalingEnabled: false } });
    expect(screen.getByText(/Autoscaling is off, so the pool is static/)).toBeInTheDocument();
    expect(screen.queryByText('Current saturation')).toBeNull();
  });

  it('schedules a seasonal sale window and deletes one', async () => {
    const h = renderPanel();
    const form = screen.getByRole('form', { name: 'Schedule a surge window' });
    fireEvent.change(within(form).getByLabelText('Event name'), { target: { value: 'Seasonal Sale' } });
    fireEvent.change(within(form).getByLabelText('Starts'), { target: { value: '2026-12-24T10:00' } });
    fireEvent.change(within(form).getByLabelText('Ends'), { target: { value: '2026-12-24T18:00' } });
    fireEvent.change(within(form).getByLabelText('Pre-warm (min)'), { target: { value: '20' } });
    fireEvent.change(within(form).getByLabelText('Target servers'), { target: { value: '5' } });
    fireEvent.click(within(form).getByRole('button', { name: 'Schedule surge window' }));
    await waitFor(() => expect(h.onCreateEvent).toHaveBeenCalledTimes(1));
    const req = h.onCreateEvent.mock.calls[0][0];
    expect(req).toMatchObject({ eventName: 'Seasonal Sale', preWarmMinutes: 20, targetMinServers: 5, expectedTrafficMultiplier: 3 });
    expect(new Date(req.startTime).getTime()).toBe(new Date('2026-12-24T10:00').getTime());

    fireEvent.change(within(form).getByLabelText('Ends'), { target: { value: '2026-12-24T09:00' } });
    fireEvent.click(within(form).getByRole('button', { name: 'Schedule surge window' }));
    expect(await screen.findByText('The end time must be after the start time.')).toBeInTheDocument();
    expect(h.onCreateEvent).toHaveBeenCalledTimes(1);

    const list = screen.getByRole('list', { name: 'Scheduled surge windows' });
    expect(list).toHaveTextContent('Seasonal Sale');
    expect(list).toHaveTextContent('≥ 5 servers');
    fireEvent.click(within(list).getByRole('button', { name: 'Delete Seasonal Sale' }));
    await waitFor(() => expect(h.onDeleteEvent).toHaveBeenCalledWith(sale));
  });

  it('renders the decisions timeline newest first', () => {
    renderPanel();
    const items = within(screen.getByRole('list', { name: 'Autoscaling decisions' })).getAllByRole('listitem');
    expect(items[0]).toHaveTextContent('Woke Server-4');
    expect(items[0]).toHaveTextContent('Latency knee');
    expect(items[0]).toHaveTextContent('saturation 58% → 72% predicted');
    expect(items[1]).toHaveTextContent('Paused Server-5');
    expect(items[1]).toHaveTextContent('Excess capacity');
  });

  it('shows a scheduled-event pre-warm decision with its event', () => {
    renderPanel({
      status: status({
        lastDecision: decision({
          action: 'SCALE_UP', reason: 'PREDICTIVE_SCHEDULED_EVENT', activeEvent: 'Seasonal Sale',
          targetServerNames: ['Server-4', 'Server-5'], outcome: 'APPLIED',
        }),
      }),
    });
    const line = screen.getByRole('status', { name: 'Latest autoscaling decision' });
    expect(line).toHaveTextContent('Scale up');
    expect(line).toHaveTextContent('Scheduled event pre-warm');
    expect(line).toHaveTextContent('Server-4, Server-5');
    expect(line).toHaveTextContent('Seasonal Sale');
    expect(line).toHaveTextContent('applied');
  });
});

describe('lifecycle states in the server pool', () => {
  const row = (name: string, st: ServerLatestMetrics['status']) =>
    ({ serverId: name, serverName: name, baseUrl: 'http://127.0.0.1:9001', status: st, aiScore: st === 'HEALTHY' ? 80 : 0,
       consecutiveFailures: 0, lastCheckedAt: null, metricsSource: null, metrics: null }) as ServerLatestMetrics;

  it('renders DRAINING and PAUSED badges with Pause / Wake actions', async () => {
    const onPause = vi.fn().mockResolvedValue(undefined);
    const onWake = vi.fn().mockResolvedValue(undefined);
    render(
      <ServerPoolTable
        servers={[row('Server-1', 'HEALTHY'), row('Server-2', 'DRAINING'), row('Server-3', 'PAUSED')]}
        colors={new Map()}
        onRemove={async () => {}}
        onPause={onPause}
        onWake={onWake}
      />,
    );
    expect(document.querySelector('[data-status="DRAINING"]')).toHaveTextContent('Draining');
    expect(document.querySelector('span[data-status="PAUSED"]')).toHaveTextContent('Paused');
    expect(screen.getByText('standby · not routed or probed')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Pause Server-2' })).toBeNull(); // already draining
    expect(screen.queryByRole('button', { name: 'Wake Server-1' })).toBeNull();

    fireEvent.click(screen.getByRole('button', { name: 'Pause Server-1' }));
    await waitFor(() => expect(onPause).toHaveBeenCalledWith(expect.objectContaining({ serverName: 'Server-1' })));
    fireEvent.click(screen.getByRole('button', { name: 'Wake Server-3' }));
    await waitFor(() => expect(onWake).toHaveBeenCalledWith(expect.objectContaining({ serverName: 'Server-3' })));
  });

  it('labels every lifecycle status and reason', () => {
    render(<StatusBadge status="PAUSED" />);
    expect(screen.getByText('Paused')).toBeInTheDocument();
    expect(reasonLabel('EXCESS_CAPACITY_SCALE_DOWN')).toBe('Excess capacity');
    expect(reasonLabel('SOMETHING_NEW')).toBe('Something new');
    expect(satPct(0.345)).toBe('35%');
    expect(satPct(null)).toBe('—');
  });
});
