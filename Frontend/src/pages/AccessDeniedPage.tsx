import { useTranslation } from '../i18n'
import { useAuthStore } from '../stores/authStore'

export default function AccessDeniedPage() {
  const { t } = useTranslation()
  const user = useAuthStore((state) => state.user)
  const logout = useAuthStore((state) => state.logout)

  return (
    <div
      data-testid="access-denied-page"
      className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
    >
      <div className="flex w-full max-w-md flex-col gap-4 rounded-large border border-line-grey bg-surface p-8 shadow-sm">
        <div className="flex items-center gap-3">
          <span className="inline-flex h-10 w-10 items-center justify-center rounded-full bg-[#a50000]/10 font-title text-sm font-bold text-[#a50000]">
            403
          </span>
          <h1 className="m-0 font-title text-xl font-bold text-anthracite">
            {t('auth.accessDeniedTitle')}
          </h1>
        </div>

        <p className="m-0 text-sm text-grey">
          {t('auth.accessDeniedDescription')}
        </p>

        {user && (
          <div className="rounded-small border border-line-grey bg-background px-3 py-2 text-xs text-grey">
            <span className="font-semibold text-anthracite">{user.name}</span>
            {user.email ? ` (${user.email})` : ''}
          </div>
        )}

        <div className="flex justify-end pt-2">
          <button
            type="button"
            className="btn btn-primary"
            onClick={() => void logout()}
          >
            {t('auth.logout')}
          </button>
        </div>
      </div>
    </div>
  )
}
