import { act, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import LoginTruckEntrance from '../../components/LoginTruckEntrance'
import TruckLoader from '../../components/TruckLoader'
import { consumeJustLoggedIn, markJustLoggedIn } from '../../services/loginTransition'

describe('loginTransition helpers', () => {
  beforeEach(() => {
    window.sessionStorage.clear()
  })

  it('consumes the post-login flag only once', () => {
    expect(consumeJustLoggedIn()).toBe(false)

    markJustLoggedIn()
    expect(consumeJustLoggedIn()).toBe(true)
    expect(consumeJustLoggedIn()).toBe(false)
  })
})

describe('TruckLoader', () => {
  it('renders the H.Essers truck loader with the provided label', () => {
    render(<TruckLoader label="Bezig met laden..." />)

    expect(screen.getByTestId('truck-loader')).toBeInTheDocument()
    expect(screen.getByText('Bezig met laden...')).toBeInTheDocument()
  })
})

describe('LoginTruckEntrance', () => {
  beforeEach(() => {
    window.sessionStorage.clear()
    vi.useFakeTimers()
  })

  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('renders children directly without animation on normal page loads', () => {
    render(
      <LoginTruckEntrance>
        <div data-testid="app-content">Dashboard</div>
      </LoginTruckEntrance>,
    )

    expect(screen.getByTestId('app-content')).toBeInTheDocument()
    expect(screen.queryByTestId('login-truck-entrance')).not.toBeInTheDocument()
  })

  it('plays the truck delivery entrance once after login and cleans up on animationEnd', () => {
    markJustLoggedIn()

    const { container } = render(
      <LoginTruckEntrance>
        <div data-testid="app-content">Dashboard</div>
      </LoginTruckEntrance>,
    )

    expect(screen.getByTestId('login-truck-entrance')).toBeInTheDocument()
    expect(screen.getByTestId('app-content')).toBeInTheDocument()

    const cab = container.querySelector('.login-cab-group')
    expect(cab).not.toBeNull()
    fireEvent.animationEnd(cab!)
    expect(screen.getByTestId('login-truck-entrance')).toBeInTheDocument()

    const truck = container.querySelector('.login-truck-tractor')
    expect(truck).not.toBeNull()
    fireEvent.animationEnd(truck!)

    expect(screen.queryByTestId('login-truck-entrance')).not.toBeInTheDocument()
    expect(screen.getByTestId('app-content')).toBeInTheDocument()
  })

  it('cleans up via fallback timeout if animationEnd does not fire', () => {
    markJustLoggedIn()

    render(
      <LoginTruckEntrance>
        <div data-testid="app-content">Dashboard</div>
      </LoginTruckEntrance>,
    )

    expect(screen.getByTestId('login-truck-entrance')).toBeInTheDocument()

    act(() => {
      vi.advanceTimersByTime(2950)
    })

    expect(screen.queryByTestId('login-truck-entrance')).not.toBeInTheDocument()
    expect(screen.getByTestId('app-content')).toBeInTheDocument()
  })

  it('skips the entrance animation when prefers-reduced-motion is enabled', () => {
    const originalMatchMedia = window.matchMedia
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      writable: true,
      value: vi.fn().mockReturnValue({
        matches: true,
        media: '(prefers-reduced-motion: reduce)',
        onchange: null,
        addListener: vi.fn(),
        removeListener: vi.fn(),
        addEventListener: vi.fn(),
        removeEventListener: vi.fn(),
        dispatchEvent: vi.fn(),
      } as MediaQueryList),
    })

    try {
      markJustLoggedIn()

      render(
        <LoginTruckEntrance>
          <div data-testid="app-content">Dashboard</div>
        </LoginTruckEntrance>,
      )

      expect(screen.queryByTestId('login-truck-entrance')).not.toBeInTheDocument()
      expect(screen.getByTestId('app-content')).toBeInTheDocument()
      expect(consumeJustLoggedIn()).toBe(false)
    } finally {
      Object.defineProperty(window, 'matchMedia', {
        configurable: true,
        writable: true,
        value: originalMatchMedia,
      })
    }
  })
})
