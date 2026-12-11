// Mirrors backend-gateway's management API (camelCase). See CONTRACTS.md §3 and §6.

export type RoutingStrategy = 'AI_WEIGHTED' | 'ROUND_ROBIN';
/** DRAINING / PAUSED are autoscaling lifecycle states: never routed, PAUSED is standby capacity. */
export type ServerStatus = 'HEALTHY' | 'DEGRADED' | 'DOWN' | 'CIRCUIT_OPEN' | 'DRAINING' | 'PAUSED';

export type Role = 'CUSTOMER' | 'ADMIN';

export interface Customer {
  id: string;
  name: string;
  email: string;
  role: Role;
  createdAt: string;
  updatedAt: string;
}

export interface AuthResponse {
  accessToken: string;
  tokenType: string;
  expiresIn: number;
  expiresAt: string;
  customer: Customer;
}

export interface WebsiteSummary {
  id: string;
  name: string;
  domainHost: string;
  routingStrategy: RoutingStrategy;
  isActive: boolean;
  serverCount: number;
  healthyServerCount: number;
  /** AI autoscaling policy (off by default). */
  autoscalingEnabled: boolean;
  minActiveServers: number;
  maxActiveServers: number;
  cooldownSeconds: number;
  /** Gateway rate limits (token buckets); absent = off. */
  requestsPerSecond?: number | null;
  burstCapacity?: number | null;
  perClientRequestsPerSecond?: number | null;
  perClientBurstCapacity?: number | null;
  createdAt: string;
  updatedAt: string;
}

export interface BackendServer {
  id: string;
  websiteId: string;
  serverName: string;
  baseUrl: string;
  healthEndpoint: string;
  metricsEndpoint: string;
  status: ServerStatus;
  aiScore: number;
  consecutiveFailures: number;
  lastCheckedAt: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface WebsiteDetail extends WebsiteSummary {
  servers: BackendServer[];
}

export interface CreateWebsiteRequest {
  name: string;
  domainHost: string;
  routingStrategy?: RoutingStrategy;
}

export interface UpdateWebsiteRequest {
  name?: string;
  domainHost?: string;
  routingStrategy?: RoutingStrategy;
  isActive?: boolean;
  autoscalingEnabled?: boolean;
  minActiveServers?: number;
  maxActiveServers?: number;
  cooldownSeconds?: number;
  /** 0 removes the limit. A burst must be at least its rate. */
  requestsPerSecond?: number;
  burstCapacity?: number;
  perClientRequestsPerSecond?: number;
  perClientBurstCapacity?: number;
}

export interface CreateServerRequest {
  serverName: string;
  baseUrl: string;
  healthEndpoint?: string;
  metricsEndpoint?: string;
}

/** One sample. Null means "not reported" (never zero). */
export interface MetricValues {
  cpuUsage: number | null;
  memoryUsage: number | null;
  responseTimeMs: number | null;
  activeConnections: number | null;
  /** Fraction 0-1. */
  errorRate: number | null;
  /** Only on history samples: the score that sample's poll cycle assigned. */
  aiScore?: number | null;
  recordedAt: string | null;
}

export interface ServerLatestMetrics {
  serverId: string;
  serverName: string;
  baseUrl: string;
  status: ServerStatus;
  aiScore: number;
  consecutiveFailures: number;
  lastCheckedAt: string | null;
  metricsSource: 'SMOOTHED' | 'RAW' | null;
  metrics: MetricValues | null;
}

export interface WebsiteLatestMetrics {
  websiteId: string;
  domainHost: string;
  routingStrategy: RoutingStrategy;
  servers: ServerLatestMetrics[];
}

export interface WebsiteMetricHistory {
  websiteId: string;
  limit: number;
  servers: { serverId: string; serverName: string; samples: MetricValues[] }[];
}

export interface PollCycleResult {
  websiteId: string;
  trigger: string;
  startedAt: string;
  durationMs: number;
  serversPolled: number;
  healthy: number;
  degraded: number;
  unavailable: number;
  scoringSource: string | null;
  modelVersion: string | null;
}

export interface PollNowResponse {
  cycle: PollCycleResult;
  latest: WebsiteLatestMetrics;
}

export interface ServerTraffic {
  serverId: string;
  serverName: string;
  status: ServerStatus;
  aiScore: number;
  routedRequests: number;
  failedAttempts: number;
  percentage: number;
}

export interface WebsiteTraffic {
  websiteId: string;
  websiteName: string;
  domainHost: string;
  routingStrategy: RoutingStrategy;
  since: string | null;
  totalRequests: number;
  successfulResponses: number;
  failedResponses: number;
  retriedRequests: number;
  /** totalRequests = acceptedRequests + rejectedRateLimited (older gateways omit both). */
  acceptedRequests?: number;
  rejectedRateLimited?: number;
  totalRoutedAttempts: number;
  servers: ServerTraffic[];
}

// ---- AI autoscaling (CONTRACTS.md §7-§8). Saturations are fractions 0-1.

export type ScaleAction = 'SCALE_UP' | 'SCALE_DOWN' | 'HOLD';

export interface AutoscalingDecision {
  evaluatedAt: string;
  /** ML_ENGINE, or FALLBACK (policy bounds + scheduled events only) while ml-engine is unreachable. */
  source: 'ML_ENGINE' | 'FALLBACK';
  modelVersion: string | null;
  action: ScaleAction;
  reason: string;
  explanation: string | null;
  currentSaturation: number | null;
  predictedSaturation: number | null;
  currentRps: number | null;
  predictedRps: number | null;
  confidence: number | null;
  activeServers: number | null;
  desiredActiveServers: number | null;
  latencyElasticity: number | null;
  kneeSaturation: number | null;
  comfortSaturation: number | null;
  activeEvent: string | null;
  targetServerIds: string[];
  targetServerNames: string[];
  /** APPLIED, NO_ACTION, COOLDOWN, SETTLING, REJECTED or FAILED. */
  outcome: string | null;
  servers: { serverId: string; serverName: string; status: ServerStatus; saturation: number | null }[];
}

export interface AutoscalingStatus {
  websiteId: string;
  autoscalingEnabled: boolean;
  minActiveServers: number;
  maxActiveServers: number;
  cooldownSeconds: number;
  activeServers: number;
  drainingServers: number;
  pausedServers: number;
  unavailableServers: number;
  lastActionAt: string | null;
  cooldownRemainingSeconds: number;
  rpsHistory: number[];
  lastDecision: AutoscalingDecision | null;
}

export interface ScalingEvent {
  id: number;
  timestamp: string;
  action: 'SCALE_UP' | 'SCALE_DOWN';
  trigger: 'AUTOSCALER' | 'MANUAL';
  serverId: string | null;
  serverName: string | null;
  resultingStatus: ServerStatus | null;
  currentSaturation: number | null;
  predictedSaturation: number | null;
  predictedRps: number | null;
  confidence: number | null;
  reason: string;
  explanation: string | null;
  modelVersion: string | null;
}

export type TrafficEventPhase = 'SCHEDULED' | 'PRE_WARMING' | 'ACTIVE' | 'ENDED';

export interface TrafficEvent {
  id: string;
  websiteId: string;
  eventName: string;
  startTime: string;
  endTime: string;
  preWarmMinutes: number;
  targetMinServers: number;
  expectedTrafficMultiplier: number;
  phase: TrafficEventPhase;
  createdAt: string;
}

export interface CreateTrafficEventRequest {
  eventName: string;
  startTime: string;
  endTime: string;
  preWarmMinutes?: number;
  targetMinServers?: number;
  expectedTrafficMultiplier?: number;
}

// ---- Platform admin (/api/admin/**, ADMIN role only)

export interface AdminOverview {
  totalCustomers: number;
  totalAdmins: number;
  totalWebsites: number;
  activeWebsites: number;
  servers: { total: number; healthy: number; degraded: number; down: number; circuitOpen: number; unhealthy: number; draining?: number; paused?: number };
  /** In-memory counters since the gateway started (`since` is null before the first routed request). */
  traffic: { since: string | null; totalRequests: number; successfulResponses: number; failedResponses: number; retriedRequests: number; acceptedRequests?: number; rejectedRateLimited?: number };
  generatedAt: string;
}

export interface AdminServer {
  id: string;
  serverName: string;
  baseUrl: string;
  status: ServerStatus;
  aiScore: number;
  consecutiveFailures: number;
  lastCheckedAt: string | null;
  routedRequests: number;
  metricsSource: 'SMOOTHED' | 'RAW' | null;
  metrics: MetricValues | null;
}

export interface AdminWebsite {
  id: string;
  name: string;
  domainHost: string;
  routingStrategy: RoutingStrategy;
  isActive: boolean;
  customerId: string;
  customerName: string;
  customerEmail: string;
  serverCount: number;
  healthyServerCount: number;
  totalRequests: number;
  servers: AdminServer[];
  createdAt: string;
}

export interface AdminCustomer {
  id: string;
  name: string;
  email: string;
  role: Role;
  websiteCount: number;
  serverCount: number;
  healthyServerCount: number;
  createdAt: string;
}

/** CONTRACTS.md §3 error body. */
export interface ApiErrorBody {
  timestamp?: string;
  status?: number;
  error?: string;
  message?: string;
  path?: string;
  fieldErrors?: Record<string, string>;
}
