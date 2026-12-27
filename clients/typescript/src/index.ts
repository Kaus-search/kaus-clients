export { WagonClient, incr, setCounter, setField } from './client.js';
export type { WagonClientOptions, SearchOptions } from './client.js';
export { Transport } from './http.js';
export type { FetchImpl, RetryOptions, TransportOptions } from './http.js';
export {
  AlreadyExistsError,
  BadRequestError,
  ConnectionError,
  DocNotFoundError,
  ForbiddenError,
  IndexNotFoundError,
  WagonApiError,
  WagonError,
  ServerError,
  TimeoutError,
  TooCostlyError,
  TooManyRequestsError,
  UnauthenticatedError,
  NotLeaderError,
  QueryNotFoundError,
  VersionConflictError,
} from './errors.js';
export type { WagonErrorType } from './errors.js';
export * from './types.js';
