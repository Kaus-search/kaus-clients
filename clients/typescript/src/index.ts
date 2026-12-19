export { KausClient, incr, setCounter, setField } from './client.js';
export type { KausClientOptions, SearchOptions } from './client.js';
export { Transport } from './http.js';
export type { FetchImpl, RetryOptions, TransportOptions } from './http.js';
export {
  AlreadyExistsError,
  BadRequestError,
  ConnectionError,
  DocNotFoundError,
  ForbiddenError,
  IndexNotFoundError,
  KausApiError,
  KausError,
  ServerError,
  TimeoutError,
  TooCostlyError,
  TooManyRequestsError,
  UnauthenticatedError,
  NotLeaderError,
  QueryNotFoundError,
  VersionConflictError,
} from './errors.js';
export type { KausErrorType } from './errors.js';
export * from './types.js';
