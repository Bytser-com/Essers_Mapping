import '@testing-library/jest-dom/vitest'
import React from 'react'
import { beforeEach } from 'vitest'
import { useAuthStore } from '../stores/authStore'

globalThis.React = React

// Default test browser locale to Dutch so existing Dutch-language tests stay deterministic.
// i18n tests explicitly override navigator.language / navigator.languages when testing English.
if (typeof navigator !== 'undefined') {
  Object.defineProperty(navigator, 'language', { value: 'nl-BE', configurable: true })
  Object.defineProperty(navigator, 'languages', { value: ['nl-BE', 'nl'], configurable: true })
}

// Default to an authenticated analyst in isolated component tests so existing non-auth tests
// render protected routes cleanly. Auth test suites explicitly override or reset authStore.
beforeEach(() => {
  useAuthStore.setState({
    status: 'authenticated',
    user: {
      id: 'test-analyst-1',
      name: 'Analist A',
      username: 'analist.a',
      email: 'analist.a@essers.com',
      roles: ['analyst'],
      primaryRole: 'analyst',
      hasRequiredRole: true,
    },
    accessToken: null,
    requiredRole: 'analyst',
    error: null,
  })
})
