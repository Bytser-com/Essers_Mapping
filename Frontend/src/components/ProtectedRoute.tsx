import { useEffect, useRef, type ReactNode } from 'react'
import { useLocation } from 'react-router-dom'
import { useTranslation } from '../i18n'
import AccessDeniedPage from '../pages/AccessDeniedPage'
import { useAuthStore } from '../stores/authStore'

type ProtectedRouteProps = {
  children: ReactNode
}

export default function ProtectedRoute({ children }: Readonly<ProtectedRouteProps>) {
  const { t } = useTranslation()
  const location = useLocation()
  const status = useAuthStore((state) => state.status)
  const user = useAuthStore((state) => state.user)
  const error = useAuthStore((state) => state.error)
  const initialize = useAuthStore((state) => state.initialize)
  const login = useAuthStore((state) => state.login)
  const redirectedRef = useRef(false)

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
      <div
        data-testid="auth-loading"
        className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
      >
        <div className="flex flex-col items-center gap-3">
          <div className="h-8 w-8 animate-spin rounded-full border-4 border-[#a50000] border-t-transparent" />
          <p className="m-0 text-sm text-grey">{t('auth.loading')}</p>
        </div>
      </div>
    )
  }

  if (status === 'unauthenticated') {
    return (
      <div
        data-testid="auth-redirecting"
        className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
      >
        <div className="flex flex-col items-center gap-3">
          <div className="h-8 w-8 animate-spin rounded-full border-4 border-[#a50000] border-t-transparent" />
          <p className="m-0 text-sm text-grey">{t('auth.redirectingToLogin')}</p>
        </div>
      </div>
    )
  }

  if (status === 'session_expired') {
    return (
      <div
        data-testid="session-expired-page"
        className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
      >
        <div className="flex w-full max-w-md flex-col gap-4 rounded-large border border-line-grey bg-surface p-8 shadow-sm">
          <h1 className="m-0 font-title text-xl font-bold text-anthracite">
            {t('auth.sessionExpiredTitle')}
          </h1>
          <p className="m-0 text-sm text-grey">
            {t('auth.sessionExpiredDescription')}
          </p>
          <div className="flex justify-end pt-2">
            <button type="button" className="btn btn-primary" onClick={() => void login(returnTo)}>
              {t('auth.loginAgain')}
            </button>
          </div>
        </div>
      </div>
    )
  }

  if (status === 'error') {
    return (
      <div
        data-testid="auth-error-page"
        className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
      >
        <div className="flex w-full max-w-md flex-col gap-4 rounded-large border border-line-grey bg-surface p-8 shadow-sm">
          <h1 className="m-0 font-title text-xl font-bold text-anthracite">
            {t('auth.errorTitle')}
          </h1>
          <p className="m-0 text-sm text-grey">
            {error || t('auth.errorDescription')}
          </p>
          <div className="flex justify-end pt-2">
            <button type="button" className="btn btn-primary" onClick={() => void login(returnTo)}>
              {t('auth.loginAgain')}
            </button>
          </div>
        </div>
      </div>
    )
  }

  if (!user || !user.hasRequiredRole) {
    return <AccessDeniedPage />
  }

  return <>{children}</>
}
