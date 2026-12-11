import { describe, expect, it, vi } from 'vitest';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import type { WebsiteDetail } from '../api/types';
import { RateLimitPanel, validateRateLimits } from '../components/console/RateLimitPanel';

const site: WebsiteDetail = {
  id: 'w1',
  name: 'sample_clg',
  domainHost: 'sample-clg.local',
  routingStrategy: 'AI_WEIGHTED',
  isActive: true,
  serverCount: 3,
  healthyServerCount: 3,
  autoscalingEnabled: false,
  minActiveServers: 2,
  maxActiveServers: 5,
  cooldownSeconds: 25,
  servers: [],
  createdAt: '2026-12-08T10:00:00Z',
  updatedAt: '2026-12-08T10:00:00Z',
};

const blank = { requestsPerSecond: '', burstCapacity: '', perClientRequestsPerSecond: '', perClientBurstCapacity: '' };

function renderPanel(website: WebsiteDetail = site) {
  const onUpdate = vi.fn().mockResolvedValue(undefined);
  const utils = render(<RateLimitPanel website={website} onUpdate={onUpdate} />);
  return { onUpdate, ...utils };
}

describe('validateRateLimits', () => {
  it('treats blank and 0 as off and always sends all four fields', () => {
    expect(validateRateLimits(blank)).toEqual({
      errors: {},
      request: { requestsPerSecond: 0, burstCapacity: 0, perClientRequestsPerSecond: 0, perClientBurstCapacity: 0 },
    });
    expect(validateRateLimits({ ...blank, requestsPerSecond: '0', perClientRequestsPerSecond: ' 5 ' }).request).toEqual({
      requestsPerSecond: 0,
      burstCapacity: 0,
      perClientRequestsPerSecond: 5,
      perClientBurstCapacity: 0,
    });
  });

  it('requires burst >= rate when both are entered, for each limit', () => {
    const r = validateRateLimits({ requestsPerSecond: '100', burstCapacity: '50', perClientRequestsPerSecond: '10', perClientBurstCapacity: '5' });
    expect(r.request).toBeNull();
    expect(r.errors.burstCapacity).toMatch(/at least the rate \(100\)/);
    expect(r.errors.perClientBurstCapacity).toMatch(/at least the rate \(10\)/);
    // equal is fine; a blank burst means "same as the rate"
    expect(validateRateLimits({ ...blank, requestsPerSecond: '100', burstCapacity: '100' }).errors).toEqual({});
    expect(validateRateLimits({ ...blank, perClientRequestsPerSecond: '10' }).errors).toEqual({});
  });

  it('rejects negatives, decimals, text and values over the maximum', () => {
    for (const bad of ['-1', '1.5', 'abc', '1e3', '1000001']) {
      expect(validateRateLimits({ ...blank, requestsPerSecond: bad }).errors.requestsPerSecond).toMatch(/Whole number/);
    }
    expect(validateRateLimits({ ...blank, burstCapacity: '10000000' }).errors).toEqual({});
    expect(validateRateLimits({ ...blank, burstCapacity: '10000001' }).errors.burstCapacity).toMatch(/10,000,000|10000000/);
  });
});

describe('RateLimitPanel', () => {
  it('shows both limits off with the "blank or 0 disables" help', () => {
    renderPanel();
    expect(screen.getByText(/Leave a field blank or enter 0 to turn that limit off/)).toBeInTheDocument();
    expect(screen.getAllByText('off')).toHaveLength(2);
    expect(screen.getByRole('button', { name: 'Save rate limits' })).toBeDisabled();
  });

  it('saves global and per-client limits through onUpdate', async () => {
    const { onUpdate } = renderPanel();
    fireEvent.change(screen.getByLabelText('Requests / second'), { target: { value: '100' } });
    fireEvent.change(screen.getByLabelText('Burst capacity'), { target: { value: '200' } });
    fireEvent.change(screen.getByLabelText('Requests / second per client'), { target: { value: '5' } });
    const save = screen.getByRole('button', { name: 'Save rate limits' });
    await waitFor(() => expect(save).toBeEnabled());
    fireEvent.click(save);
    await waitFor(() =>
      expect(onUpdate).toHaveBeenCalledWith({ requestsPerSecond: 100, burstCapacity: 200, perClientRequestsPerSecond: 5, perClientBurstCapacity: 0 }),
    );
  });

  it('blocks saving while a burst is below its rate', () => {
    const { onUpdate } = renderPanel();
    fireEvent.change(screen.getByLabelText('Requests / second per client'), { target: { value: '10' } });
    fireEvent.change(screen.getByLabelText('Burst capacity per client'), { target: { value: '4' } });
    expect(screen.getByText('Must be at least the rate (10)')).toBeInTheDocument();
    expect(screen.getByLabelText('Burst capacity per client')).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByRole('button', { name: 'Save rate limits' })).toBeDisabled();
    fireEvent.submit(screen.getByRole('form', { name: 'Rate limiting settings' }));
    expect(onUpdate).not.toHaveBeenCalled();
  });

  it('prefills saved limits and clears one by blanking it', async () => {
    const limited = { ...site, requestsPerSecond: 50, burstCapacity: 80, perClientRequestsPerSecond: 2 };
    const { onUpdate } = renderPanel(limited);
    expect(screen.getByText('50 req/s, burst 80')).toBeInTheDocument();
    expect(screen.getByText('2 req/s, burst 2')).toBeInTheDocument();
    expect(screen.getByLabelText('Requests / second')).toHaveValue(50);

    fireEvent.change(screen.getByLabelText('Requests / second per client'), { target: { value: '' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save rate limits' }));
    await waitFor(() =>
      expect(onUpdate).toHaveBeenCalledWith({ requestsPerSecond: 50, burstCapacity: 80, perClientRequestsPerSecond: 0, perClientBurstCapacity: 0 }),
    );
  });

  it('typing 0 into an empty field is not a change, and Discard restores the saved values', () => {
    renderPanel({ ...site, requestsPerSecond: 10 });
    fireEvent.change(screen.getByLabelText('Burst capacity'), { target: { value: '0' } });
    expect(screen.getByRole('button', { name: 'Save rate limits' })).toBeDisabled();
    fireEvent.change(screen.getByLabelText('Requests / second'), { target: { value: '20' } });
    fireEvent.click(screen.getByRole('button', { name: 'Discard changes' }));
    expect(screen.getByLabelText('Requests / second')).toHaveValue(10);
  });

  it('shows the server error when saving fails', async () => {
    const onUpdate = vi.fn().mockRejectedValue(new Error('burstCapacity must be at least requestsPerSecond (10)'));
    render(<RateLimitPanel website={site} onUpdate={onUpdate} />);
    fireEvent.change(screen.getByLabelText('Requests / second'), { target: { value: '10' } });
    fireEvent.click(screen.getByRole('button', { name: 'Save rate limits' }));
    expect(await screen.findByText(/must be at least requestsPerSecond/)).toBeInTheDocument();
  });
});
