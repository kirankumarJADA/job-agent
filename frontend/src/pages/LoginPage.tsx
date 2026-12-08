import React, { useState } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';

import { AuthLayout } from '../components/AuthLayout';
import { AuthNotice } from '../components/AuthNotice';
import { FirebaseConfigNotice } from '../components/FirebaseConfigNotice';
import { FormField } from '../components/FormField';
import { GoogleButton } from '../components/GoogleButton';
import { useAuth } from '../context/AuthContext';
import { ApiError } from '../api/client';
import { AuthFailure } from '../firebase/authService';
import { validateSignIn, isValid, type FieldErrors, type SignInField } from '../auth/validation';

/**
 * Sign in.
 *
 * Validation runs on submit rather than on every keystroke, so the form does
 * not shout at someone who is still typing; once a field has been shown as
 * invalid it re-validates as they type, so the message clears as soon as it is
 * fixed.
 */
export const LoginPage: React.FC = () => {
  const { login, signInWithGoogle, firebaseConfigured, missingFirebaseKeys } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();

  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [errors, setErrors] = useState<FieldErrors<SignInField>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const [googleSubmitting, setGoogleSubmitting] = useState(false);

  /** Where to land after signing in — set by ProtectedRoute when it redirected. */
  const redirectTo = (location.state as { from?: string } | null)?.from ?? '/';

  const updateField = (field: SignInField, value: string, setter: (v: string) => void) => {
    setter(value);
    setFormError(null);
    if (errors[field]) {
      setErrors(validateSignIn({ email, password, [field]: value }));
    }
  };

  const handleSubmit = async (event: React.FormEvent) => {
    event.preventDefault();
    setFormError(null);

    const validation = validateSignIn({ email, password });
    setErrors(validation);
    if (!isValid(validation)) {
      return;
    }

    setSubmitting(true);
    try {
      await login(email, password);
      // The route guards resolve where this actually lands: a visitor whose
      // email is still unverified is sent to the verification screen, everyone
      // else straight to where they were headed.
      navigate(redirectTo, { replace: true });
    } catch (error) {
      setFormError(describeSignInFailure(error));
    } finally {
      setSubmitting(false);
    }
  };

  const handleGoogle = async () => {
    setFormError(null);
    setGoogleSubmitting(true);
    try {
      await signInWithGoogle();
      navigate(redirectTo, { replace: true });
    } catch (error) {
      setFormError(describeSignInFailure(error));
    } finally {
      setGoogleSubmitting(false);
    }
  };

  return (
    <AuthLayout
      eyebrow="Sign in"
      title="Welcome back"
      subtitle="Sign in to pick up your job search where you left off."
      footer={
        <>
          Don&apos;t have an account?{' '}
          <Link to="/signup" className="font-semibold text-forest-700 hover:text-forest-900">
            Create one
          </Link>
        </>
      }
    >
      {!firebaseConfigured && <FirebaseConfigNotice missingKeys={missingFirebaseKeys} />}

      {formError && <AuthNotice tone="error">{formError}</AuthNotice>}

      {/*
        Kept enabled even without Firebase configuration, so the layout and the
        validation messages are still verifiable; submitting surfaces the same
        configuration notice rather than silently doing nothing.
      */}
      <form onSubmit={handleSubmit} className="space-y-4" noValidate>
        <FormField
          label="Email Address"
          type="email"
          value={email}
          onChange={(value) => updateField('email', value, setEmail)}
          placeholder="you@company.com"
          autoComplete="email"
          autoFocus
          disabled={submitting}
          error={errors.email}
        />

        <div>
          <FormField
            label="Password"
            type="password"
            revealable
            value={password}
            onChange={(value) => updateField('password', value, setPassword)}
            placeholder="••••••••"
            autoComplete="current-password"
            disabled={submitting}
            error={errors.password}
          />
          <div className="mt-2 text-right">
            <Link
              to="/forgot-password"
              className="text-xs font-medium text-forest-700 hover:text-forest-900"
            >
              Forgot your password?
            </Link>
          </div>
        </div>

        <button
          type="submit"
          disabled={submitting || googleSubmitting}
          className="w-full rounded-lg bg-forest-900 px-4 py-2.5 font-semibold text-cream-50 transition-colors hover:bg-forest-800 focus:outline-none focus:ring-2 focus:ring-forest-600 focus:ring-offset-2 focus:ring-offset-cream-50 disabled:cursor-not-allowed disabled:opacity-50"
        >
          {submitting ? 'Signing in…' : 'Sign In'}
        </button>

        <div className="flex items-center gap-3" aria-hidden="true">
          <div className="h-px flex-1 bg-line" />
          <span className="text-xs font-medium uppercase tracking-wider text-ink-faint">or</span>
          <div className="h-px flex-1 bg-line" />
        </div>

        <GoogleButton onClick={handleGoogle} disabled={submitting || googleSubmitting} />
      </form>
    </AuthLayout>
  );
};

/**
 * Turns a sign-in failure into something the person can act on — never a raw
 * Firebase or backend exception.
 *
 * Firebase errors arrive pre-mapped (AuthFailure carries friendly text). The
 * backend exchange is mapped by status: a 403 about an invite code means the
 * Google identity belongs to no account yet and registration is gated, which
 * on this screen reads as "use Sign Up".
 */
export function describeSignInFailure(error: unknown): string {
  if (error instanceof AuthFailure) {
    return error.message;
  }
  if (error instanceof ApiError) {
    if (error.status === 0) {
      // The server was never reached (ApiNetworkError): its message says what to do.
      return error.message;
    }
    if (error.status === 403 && error.message.includes('invite')) {
      return 'There is no account for this Google identity yet, and registration needs an invite code. Use Create account below.';
    }
    if (error.status === 401) {
      return 'Your sign-in could not be verified. Please try again.';
    }
    if (error.status >= 500) {
      return 'The server could not complete sign-in. Please try again in a moment.';
    }
    return 'Sign-in failed. Please try again.';
  }
  if (error instanceof Error) {
    return error.message;
  }
  return 'Sign-in failed. Please try again.';
}
