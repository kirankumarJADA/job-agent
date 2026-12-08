// @vitest-environment jsdom
import { afterEach, describe, expect, it, vi } from 'vitest';
import { ApiError, ApiNetworkError, NETWORK_ERROR_MESSAGE, apiDownload, apiFetch } from './client';
import { describeSignInFailure } from '../pages/LoginPage';
import { describeSignUpFailure } from '../pages/SignUpPage';

/**
 * A request the browser cannot complete — no connection, the server unreachable, or a CORS refusal because the page
 * was opened from an address the API does not trust — rejects with a bare TypeError("Failed to fetch"). That text
 * reached the sign-in form verbatim. It must arrive as an ApiNetworkError with actionable copy instead.
 */
describe('network failures', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  const failingFetch = () => vi.fn(async () => {
    throw new TypeError('Failed to fetch');
  });

  it('turns a failed fetch into an ApiNetworkError with status 0 and actionable copy', async () => {
    vi.stubGlobal('fetch', failingFetch());

    const error = await apiFetch('/auth/firebase/session', { method: 'POST', body: '{}' }).catch((e: unknown) => e);

    expect(error).toBeInstanceOf(ApiNetworkError);
    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(0);
    expect((error as Error).message).toBe(NETWORK_ERROR_MESSAGE);
    expect((error as Error).message).not.toContain('Failed to fetch');
  });

  it('does the same for authenticated downloads', async () => {
    vi.stubGlobal('fetch', failingFetch());

    const error = await apiDownload('/resume-intelligence/cv/1/artifact', 'cv.pdf').catch((e: unknown) => e);

    expect(error).toBeInstanceOf(ApiNetworkError);
  });

  it('leaves a deliberately aborted request as an AbortError', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => {
      throw new DOMException('The operation was aborted.', 'AbortError');
    }));

    const error = await apiFetch('/jobs').catch((e: unknown) => e);

    expect(error).toBeInstanceOf(DOMException);
    expect((error as DOMException).name).toBe('AbortError');
  });

  it('still reports an HTTP error response as an ApiError with its status', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => new Response(JSON.stringify({ detail: 'nope' }), { status: 403 })));

    const error = await apiFetch('/jobs').catch((e: unknown) => e);

    expect(error).not.toBeInstanceOf(ApiNetworkError);
    expect((error as ApiError).status).toBe(403);
  });

  it('shows the actionable copy on the sign-in and sign-up forms, never "Failed to fetch"', () => {
    const signIn = describeSignInFailure(new ApiNetworkError());
    const signUp = describeSignUpFailure(new ApiNetworkError());

    for (const message of [signIn, signUp]) {
      expect(message).toBe(NETWORK_ERROR_MESSAGE);
      expect(message).toContain('could not be reached');
      expect(message).not.toContain('Failed to fetch');
    }
  });
});
