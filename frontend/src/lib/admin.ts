import type { AdminServer, AdminWebsite, ServerStatus } from '../api/types';

export type StatusFilter = 'ALL' | 'UNHEALTHY' | ServerStatus;

export interface ExplorerFilter {
  query: string;
  customerId: string; // '' = every tenant
  status: StatusFilter;
}

export interface ExplorerGroup {
  website: AdminWebsite;
  servers: AdminServer[];
}

function statusMatches(s: ServerStatus, f: StatusFilter): boolean {
  if (f === 'ALL') return true;
  if (f === 'UNHEALTHY') return s !== 'HEALTHY';
  return s === f;
}

/**
 * Filters the platform-wide website list for the explorer, keeping websites grouped (tenant, then domain).
 * The search matches tenant name/email, website name/domain and server name/base URL, case-insensitively; a website
 * match keeps all its servers. With a status filter, websites with no matching server are dropped.
 */
export function filterExplorer(websites: AdminWebsite[], f: ExplorerFilter): ExplorerGroup[] {
  const q = f.query.trim().toLowerCase();
  const has = (v: string) => v.toLowerCase().includes(q);
  const groups: ExplorerGroup[] = [];
  const sorted = [...websites].sort(
    (a, b) => a.customerName.localeCompare(b.customerName) || a.customerEmail.localeCompare(b.customerEmail) || a.domainHost.localeCompare(b.domainHost),
  );
  for (const w of sorted) {
    if (f.customerId && w.customerId !== f.customerId) continue;
    const siteMatch = !q || has(w.customerName) || has(w.customerEmail) || has(w.name) || has(w.domainHost);
    const servers = w.servers.filter((s) => statusMatches(s.status, f.status) && (siteMatch || has(s.serverName) || has(s.baseUrl)));
    const keepEmptySite = siteMatch && f.status === 'ALL' && w.servers.length === 0;
    if (servers.length > 0 || keepEmptySite) groups.push({ website: w, servers });
  }
  return groups;
}
