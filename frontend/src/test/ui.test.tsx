import { describe, expect, it } from 'vitest';
import { render, screen } from '@testing-library/react';
import { ScoreBar, StatusBadge } from '../components/ui';

describe('StatusBadge', () => {
  it.each([
    ['HEALTHY', 'Healthy', 'bg-green-100'],
    ['DEGRADED', 'Degraded', 'bg-yellow-100'],
    ['CIRCUIT_OPEN', 'Circuit open', 'bg-red-100'],
    ['DOWN', 'Down', 'bg-red-100'],
  ] as const)('%s is labelled and colored', (status, label, cls) => {
    render(<StatusBadge status={status} />);
    const el = screen.getByText(label).closest('span[data-status]')!;
    expect(el.className).toContain(cls);
  });
});

describe('ScoreBar', () => {
  it('clamps to 0-100 and exposes the value', () => {
    render(<ScoreBar score={123} />);
    expect(screen.getByRole('progressbar')).toHaveAttribute('aria-valuenow', '100');
  });
});
