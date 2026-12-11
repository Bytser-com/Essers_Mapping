import '@testing-library/jest-dom/vitest'
import React from 'react'

globalThis.React = React

// Default test browser locale to Dutch so existing Dutch-language tests stay deterministic.
// i18n tests explicitly override navigator.language / navigator.languages when testing English.
if (typeof navigator !== 'undefined') {
  Object.defineProperty(navigator, 'language', { value: 'nl-BE', configurable: true })
  Object.defineProperty(navigator, 'languages', { value: ['nl-BE', 'nl'], configurable: true })
}
