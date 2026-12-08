import { apiRequest } from './client';
import type {
  AdminCustomer,
  AdminOverview,
  AdminWebsite,
  AuthResponse,
  AutoscalingStatus,
  BackendServer,
  CreateTrafficEventRequest,
  CreateServerRequest,
  CreateWebsiteRequest,
  Customer,
  PollNowResponse,
  ScalingEvent,
  TrafficEvent,
  UpdateWebsiteRequest,
  WebsiteDetail,
  WebsiteLatestMetrics,
  WebsiteMetricHistory,
  WebsiteSummary,
  WebsiteTraffic,
} from './types';

const id = encodeURIComponent;

export const api = {
  login: (email: string, password: string) =>
    apiRequest<AuthResponse>('/api/auth/login', { method: 'POST', body: { email, password }, auth: false }),
  register: (name: string, email: string, password: string) =>
    apiRequest<AuthResponse>('/api/auth/register', { method: 'POST', body: { name, email, password }, auth: false }),
  me: () => apiRequest<Customer>('/api/auth/me'),

  listWebsites: (signal?: AbortSignal) => apiRequest<WebsiteSummary[]>('/api/websites', { signal }),
  getWebsite: (websiteId: string, signal?: AbortSignal) =>
    apiRequest<WebsiteDetail>(`/api/websites/${id(websiteId)}`, { signal }),
  createWebsite: (req: CreateWebsiteRequest) =>
    apiRequest<WebsiteDetail>('/api/websites', { method: 'POST', body: req }),
  updateWebsite: (websiteId: string, req: UpdateWebsiteRequest) =>
    apiRequest<WebsiteDetail>(`/api/websites/${id(websiteId)}`, { method: 'PUT', body: req }),
  deleteWebsite: (websiteId: string) => apiRequest<void>(`/api/websites/${id(websiteId)}`, { method: 'DELETE' }),

  addServer: (websiteId: string, req: CreateServerRequest) =>
    apiRequest<BackendServer>(`/api/websites/${id(websiteId)}/servers`, { method: 'POST', body: req }),
  removeServer: (websiteId: string, serverId: string) =>
    apiRequest<void>(`/api/websites/${id(websiteId)}/servers/${id(serverId)}`, { method: 'DELETE' }),

  latestMetrics: (websiteId: string, signal?: AbortSignal) =>
    apiRequest<WebsiteLatestMetrics>(`/api/websites/${id(websiteId)}/metrics/latest`, { signal }),
  metricHistory: (websiteId: string, limit = 30, signal?: AbortSignal) =>
    apiRequest<WebsiteMetricHistory>(`/api/websites/${id(websiteId)}/metrics/history?limit=${limit}`, { signal }),
  pollNow: (websiteId: string) =>
    apiRequest<PollNowResponse>(`/api/websites/${id(websiteId)}/poll-now`, { method: 'POST' }),
  traffic: (websiteId: string, signal?: AbortSignal) =>
    apiRequest<WebsiteTraffic>(`/api/websites/${id(websiteId)}/traffic`, { signal }),

  // AI autoscaling
  autoscaling: (websiteId: string, signal?: AbortSignal) =>
    apiRequest<AutoscalingStatus>(`/api/websites/${id(websiteId)}/autoscaling`, { signal }),
  scalingEvents: (websiteId: string, limit = 30, signal?: AbortSignal) =>
    apiRequest<ScalingEvent[]>(`/api/websites/${id(websiteId)}/scaling-events?limit=${limit}`, { signal }),
  trafficEvents: (websiteId: string, signal?: AbortSignal) =>
    apiRequest<TrafficEvent[]>(`/api/websites/${id(websiteId)}/traffic-events`, { signal }),
  createTrafficEvent: (websiteId: string, req: CreateTrafficEventRequest) =>
    apiRequest<TrafficEvent>(`/api/websites/${id(websiteId)}/traffic-events`, { method: 'POST', body: req }),
  deleteTrafficEvent: (websiteId: string, eventId: string) =>
    apiRequest<void>(`/api/websites/${id(websiteId)}/traffic-events/${id(eventId)}`, { method: 'DELETE' }),
  pauseServer: (websiteId: string, serverId: string) =>
    apiRequest<BackendServer>(`/api/websites/${id(websiteId)}/servers/${id(serverId)}/pause`, { method: 'POST' }),
  wakeServer: (websiteId: string, serverId: string) =>
    apiRequest<BackendServer>(`/api/websites/${id(websiteId)}/servers/${id(serverId)}/wake`, { method: 'POST' }),

  // Platform admin (ADMIN role; a CUSTOMER token gets 403).
  adminOverview: (signal?: AbortSignal) => apiRequest<AdminOverview>('/api/admin/overview', { signal }),
  adminWebsites: (signal?: AbortSignal) => apiRequest<AdminWebsite[]>('/api/admin/websites', { signal }),
  adminCustomers: (signal?: AbortSignal) => apiRequest<AdminCustomer[]>('/api/admin/customers', { signal }),
};
