import { useEffect, useRef, useState } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { useTranslation } from '../i18n'
import { useAuthStore } from '../stores/authStore'

export default function AuthCallbackPage() {
  const { t } = useTranslation()
  const location = useLocation()
  const navigate = useNavigate()
  const handleCallback = useAuthStore((state) => state.handleCallback)
  const clearLocalAuth = useAuthStore((state) => state.clearLocalAuth)
  const login = useAuthStore((state) => state.login)
  const [asyncError, setAsyncError] = useState<string | null>(null)
  const handledRef = useRef(false)

  const oauthError = new URLSearchParams(location.search).get('error')
  const oauthErrorMessage = oauthError
    ? oauthError === 'access_denied'
      ? t('auth.callbackCancelledDescription')
      : t('auth.callbackErrorDescription')
    : null
  const callbackError = oauthErrorMessage ?? asyncError

  useEffect(() => {
    if (handledRef.current) {
      return
    }
    handledRef.current = true

    if (oauthError) {
      void clearLocalAuth('unauthenticated')
      return
    }

    handleCallback()
      .then((returnTo) => {
        void navigate(returnTo, { replace: true })
      })
      .catch((err) => {
        setAsyncError(err instanceof Error ? err.message : t('auth.callbackErrorDescription'))
      })
  }, [clearLocalAuth, handleCallback, navigate, oauthError, t])

  if (callbackError) {
    return (
      <div
        data-testid="auth-callback-error"
        className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
      >
        <div className="flex w-full max-w-md flex-col gap-4 rounded-large border border-line-grey bg-surface p-8 shadow-sm">
          <h1 className="m-0 font-title text-xl font-bold text-anthracite">
            {t('auth.callbackErrorTitle')}
          </h1>
          <p className="m-0 text-sm text-grey">{callbackError}</p>
          <div className="flex justify-end pt-2">
            <button type="button" className="btn btn-primary" onClick={() => void login('/')}>
              {t('auth.loginAgain')}
            </button>
          </div>
        </div>
      </div>
    )
  }

  return (
    <div
      data-testid="auth-callback-loading"
      className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
    >
      <div className="flex flex-col items-center gap-3">
        <div className="h-8 w-8 animate-spin rounded-full border-4 border-[#a50000] border-t-transparent" />
        <p className="m-0 text-sm text-grey">{t('auth.completingLogin')}</p>
      </div>
    </div>
  )
}
