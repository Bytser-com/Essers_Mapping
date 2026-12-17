import { AuthMessageCard, AuthScreen } from '../components/AuthScreen'
import { useTranslation } from '../i18n'
import { useAuthStore } from '../stores/authStore'

// Shown when the user is logged in but has no analyst role in Keycloak (HTTP 403)
export default function AccessDeniedPage() {
  const { t } = useTranslation()
  const user = useAuthStore((state) => state.user)
  const logout = useAuthStore((state) => state.logout)

  const title = (
    <div className="flex items-center gap-3">
      <span className="inline-flex h-10 w-10 items-center justify-center rounded-full bg-[#a50000]/10 font-title text-sm font-bold text-[#a50000]">
        403
      </span>
      <h1 className="m-0 font-title text-xl font-bold text-anthracite">{t('auth.accessDeniedTitle')}</h1>
    </div>
  )

  return (
    <AuthScreen testId="access-denied-page">
      <AuthMessageCard
        title={title}
        description={t('auth.accessDeniedDescription')}
        actionLabel={t('auth.logout')}
        onAction={() => void logout()}
      >
        {/* Shows which account was used, so the analist can log in with another one */}
        {user && (
          <div className="rounded-small border border-line-grey bg-background px-3 py-2 text-xs text-grey">
            <span className="font-semibold text-anthracite">{user.name}</span>
            {user.email ? ` (${user.email})` : ''}
          </div>
        )}
      </AuthMessageCard>
    </AuthScreen>
  )
}
