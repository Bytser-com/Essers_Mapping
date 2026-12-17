import { useEffect, useRef, type ReactNode } from 'react'
import { useLocation } from 'react-router-dom'
import { useTranslation } from '../i18n'
import { AuthMessageCard, AuthScreen } from './AuthScreen'
import TruckLoader from './TruckLoader'
import AccessDeniedPage from '../pages/AccessDeniedPage'
import { useAuthStore } from '../stores/authStore'

type ProtectedRouteProps = {
  children: ReactNode
}

// Shows the app only to a logged-in analyst. Otherwise it sends the user to Keycloak or shows
// why that is not possible (session expired, login error, no analyst role).
export default function ProtectedRoute({ children }: Readonly<ProtectedRouteProps>) {
  const { t } = useTranslation()
  const location = useLocation()
  const status = useAuthStore((state) => state.status)
  const user = useAuthStore((state) => state.user)
  const error = useAuthStore((state) => state.error)
  const initialize = useAuthStore((state) => state.initialize)
  const login = useAuthStore((state) => state.login)
  // Redirect to Keycloak only once, also when the component renders again
  const redirectedRef = useRef(false)

  // After login the user comes back to exactly this page
  const returnTo = `${location.pathname}${location.search}${location.hash}`

  useEffect(() => {
    if (status === 'idle') {
      void initialize()
    }
  }, [status, initialize])

  useEffect(() => {
    if (status === 'unauthenticated' && !redirectedRef.current) {
      redirectedRef.current = true
      void login(returnTo)
    } else if (status !== 'unauthenticated') {
      redirectedRef.current = false
    }
  }, [status, login, returnTo])

  if (status === 'idle' || status === 'loading' || status === 'logging_out') {
    return (
      <AuthScreen testId="auth-loading">
        <TruckLoader label={t('auth.loading')} />
      </AuthScreen>
    )
  }

  if (status === 'unauthenticated') {
    return (
      <AuthScreen testId="auth-redirecting">
        <TruckLoader label={t('auth.redirectingToLogin')} />
      </AuthScreen>
    )
  }

  if (status === 'session_expired') {
    return (
      <AuthScreen testId="session-expired-page">
        <AuthMessageCard
          title={t('auth.sessionExpiredTitle')}
          description={t('auth.sessionExpiredDescription')}
          actionLabel={t('auth.loginAgain')}
          onAction={() => void login(returnTo)}
        />
      </AuthScreen>
    )
  }

  if (status === 'error') {
    return (
      <AuthScreen testId="auth-error-page">
        <AuthMessageCard
          title={t('auth.errorTitle')}
          description={error || t('auth.errorDescription')}
          actionLabel={t('auth.loginAgain')}
          onAction={() => void login(returnTo)}
        />
      </AuthScreen>
    )
  }

  // Logged in, but Keycloak did not give the analyst role

  if (!user || !user.hasRequiredRole) {
    return <AccessDeniedPage />
  }

  return <>{children}</>
}
