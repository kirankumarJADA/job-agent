// @vitest-environment jsdom
import React from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { MemoryRouter } from 'react-router-dom';
import { cleanup, render, screen, waitFor } from '@testing-library/react';

import { AuthProvider } from '../context/AuthContext';
import { SignUpPage } from './SignUpPage';
import { fetchRegistrationPolicy } from '../api/client';

vi.mock('../api/client', async (importOriginal) => {
  const actual = await importOriginal<typeof import('../api/client')>();
  return { ...actual, fetchRegistrationPolicy: vi.fn() };
});

const mockedPolicy = vi.mocked(fetchRegistrationPolicy);

function renderSignUp() {
  return render(
    React.createElement(AuthProvider, null, React.createElement(MemoryRouter, null, React.createElement(SignUpPage))),
  );
}

/** The invite-code field follows the server's registration policy. */
describe('sign-up invite-code field', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    // Nothing in these tests may reach a real server.
    vi.stubGlobal('fetch', vi.fn(async () => new Response('{}', { status: 401 })));
  });

  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it('is not shown when registration is open', async () => {
    mockedPolicy.mockResolvedValue({ inviteCodeRequired: false, registrationAvailable: true });

    renderSignUp();

    await waitFor(() => expect(mockedPolicy).toHaveBeenCalled());
    await waitFor(() => expect(screen.queryByText('Invite Code')).toBeNull());
    expect(screen.getByText('Full Name')).toBeTruthy();
    expect(screen.queryByText(/Registration is limited to invited users/)).toBeNull();
  });

  it('is shown and required when the server demands an invite code', async () => {
    mockedPolicy.mockResolvedValue({ inviteCodeRequired: true, registrationAvailable: true });

    renderSignUp();

    expect(await screen.findByText('Registration is limited to invited users.')).toBeTruthy();
    expect(screen.getByText('Invite Code')).toBeTruthy();
  });

  it('stays shown (fail closed) when the policy cannot be read', async () => {
    mockedPolicy.mockRejectedValue(new Error('unreachable'));

    renderSignUp();

    expect(await screen.findByText(/registration policy could not be loaded/)).toBeTruthy();
    expect(screen.getByText('Invite Code')).toBeTruthy();
  });
});
