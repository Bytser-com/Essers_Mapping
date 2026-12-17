import { useEffect, useRef, useState } from 'react'
import { useLocation, useNavigate } from 'react-router-dom'
import { useTranslation } from '../i18n'
import { AuthMessageCard, AuthScreen } from '../components/AuthScreen'
import TruckLoader from '../components/TruckLoader'
import { markJustLoggedIn } from '../services/loginTransition'
import { useAuthStore } from '../stores/authStore'

// Keycloak sends the browser back here after login (/auth/callback): finish the login and go
// back to the page the user wanted, or show why the login failed
export default function AuthCallbackPage() {
  const { t } = useTranslation()
  const location = useLocation()
  const navigate = useNavigate()
  const handleCallback = useAuthStore((state) => state.handleCallback)
  const clearLocalAuth = useAuthStore((state) => state.clearLocalAuth)
  const login = useAuthStore((state) => state.login)
  const [asyncError, setAsyncError] = useState<string | null>(null)
  // React runs effects twice in development; the login code may only be exchanged once
  const handledRef = useRef(false)

  // "access_denied" means the user cancelled the login at Keycloak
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
        // Plays the truck entrance once after this login (see LoginTruckEntrance)
        markJustLoggedIn()
        void navigate(returnTo, { replace: true })
      })
      .catch((err) => {
        setAsyncError(err instanceof Error ? err.message : t('auth.callbackErrorDescription'))
      })
  }, [clearLocalAuth, handleCallback, navigate, oauthError, t])

  if (callbackError) {
    return (
      <AuthScreen testId="auth-callback-error">
        <AuthMessageCard
          title={t('auth.callbackErrorTitle')}
          description={callbackError}
          actionLabel={t('auth.loginAgain')}
          onAction={() => void login('/')}
        />
      </AuthScreen>
    )
  }

  return (
    <AuthScreen testId="auth-callback-loading">
      <TruckLoader label={t('auth.completingLogin')} />
    </AuthScreen>
  )
}
