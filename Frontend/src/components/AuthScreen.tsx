import type { ReactNode } from 'react'

type AuthScreenProps = {
  testId: string
  children: ReactNode
}

// Full-screen centred page for the login, callback and access screens, shown without the sidebar
export function AuthScreen({ testId, children }: Readonly<AuthScreenProps>) {
  return (
    <div
      data-testid={testId}
      className="flex min-h-screen flex-col items-center justify-center bg-background p-6 text-anthracite"
    >
      {children}
    </div>
  )
}

type AuthMessageCardProps = {
  title: ReactNode
  description: ReactNode
  actionLabel: string
  onAction: () => void
  // Extra content between the description and the button, e.g. the signed-in user
  children?: ReactNode
}

// Card with a title, an explanation and one button (log in again, log out)
export function AuthMessageCard({ title, description, actionLabel, onAction, children }: Readonly<AuthMessageCardProps>) {
  return (
    <div className="flex w-full max-w-md flex-col gap-4 rounded-large border border-line-grey bg-surface p-8 shadow-sm">
      {typeof title === 'string' ? <h1 className="m-0 font-title text-xl font-bold text-anthracite">{title}</h1> : title}
      <p className="m-0 text-sm text-grey">{description}</p>
      {children}
      <div className="flex justify-end pt-2">
        <button type="button" className="btn btn--primary" onClick={onAction}>
          {actionLabel}
        </button>
      </div>
    </div>
  )
}
