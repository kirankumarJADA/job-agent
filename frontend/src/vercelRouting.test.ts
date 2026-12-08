import { existsSync, readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';

const frontendRoot = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const config = JSON.parse(readFileSync(resolve(frontendRoot, 'vercel.json'), 'utf8')) as {
  $schema: string;
  rewrites: Array<{ source: string; destination: string }>;
};

describe('Vercel SPA routing', () => {
  it('rewrites every current React Router page to the SPA entrypoint', () => {
    const routes = [
      '/login',
      '/signup',
      '/forgot-password',
      '/verify-email',
      '/jobs',
      '/jobs/:id',
      '/profile',
      '/preferences',
      '/models',
      '/sources',
      '/logs',
      '/applications',
      '/review-queue',
      '/approval-rules',
      '/auto-apply',
      '/auto-apply-activity',
      '/sandbox-registrations',
    ];
    const sources = config.rewrites.map(({ source }) => source);

    expect(sources).toEqual(routes);
    expect(config.rewrites.every(({ destination }) => destination === '/index.html')).toBe(true);
  });

  it('wires /sandbox-registrations across App routes, Navigation, and Vercel rewrites', () => {
    const sources = config.rewrites.map(({ source }) => source);
    const appSource = readFileSync(resolve(frontendRoot, 'src/App.tsx'), 'utf8');
    const navSource = readFileSync(resolve(frontendRoot, 'src/components/Navigation.tsx'), 'utf8');

    expect(sources).toContain('/sandbox-registrations');
    expect(appSource).toContain('path="/sandbox-registrations"');
    expect(navSource).toContain("path: '/sandbox-registrations'");
  });

  it('does not add API, asset, or generic catch-all rewrites', () => {
    const sources = config.rewrites.map(({ source }) => source);

    expect(sources).not.toContain('/api/:path*');
    expect(sources).not.toContain('/assets/:path*');
    expect(sources).not.toContain('/:path*');
    expect(sources.every((source) => !source.startsWith('/api/'))).toBe(true);
    expect(sources.every((source) => !source.startsWith('/assets/'))).toBe(true);
  });

  it('sends the Vercel production alias to the canonical domain the API accepts', () => {
    // The backend's CORS allowlist trusts only the canonical domain. Sign-in from the
    // job-agent-beige.vercel.app alias was refused by CORS and surfaced as "Failed to fetch".
    const redirects = (config as unknown as {
      redirects?: Array<{ source: string; has?: Array<{ type: string; value: string }>; destination: string; permanent: boolean }>;
    }).redirects ?? [];
    const alias = redirects.find((r) => r.has?.some((h) => h.type === 'host' && h.value === 'job-agent-beige.vercel.app'));

    expect(alias).toBeDefined();
    expect(alias?.source).toBe('/:path*');
    expect(alias?.destination).toBe('https://www.aplivenosi.com/:path*');
    // Only that one host is redirected: no unconditional redirect may take over every request.
    expect(redirects.every((r) => (r.has ?? []).some((h) => h.type === 'host'))).toBe(true);
  });

  it('keeps the Vercel configuration alongside the SPA entrypoint in frontend root', () => {
    expect(config.$schema).toBe('https://openapi.vercel.sh/vercel.json');
    expect(existsSync(resolve(frontendRoot, 'index.html'))).toBe(true);
  });
});
