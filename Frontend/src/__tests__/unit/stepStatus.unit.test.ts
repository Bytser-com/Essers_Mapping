import { describe, expect, it } from 'vitest'
import { STEP_STATUS_LABELS, toStepStatus } from '../../services/stepStatus'

describe('stepStatus', () => {
  it('TC-63-01 has a Dutch label for each of the four statuses', () => {
    // Assert
    expect(STEP_STATUS_LABELS).toEqual({
      NOT_RUN: 'Niet uitgevoerd',
      RUNNING: 'Bezig',
      SUCCEEDED: 'Geslaagd',
      FAILED: 'Mislukt',
    })
  })

  it.each(['NOT_RUN', 'RUNNING', 'SUCCEEDED', 'FAILED'])('keeps the known status %s', (status) => {
    // Act + Assert
    expect(toStepStatus(status)).toBe(status)
  })

  it('accepts lower case and spaces', () => {
    // Act + Assert
    expect(toStepStatus(' succeeded ')).toBe('SUCCEEDED')
  })

  it.each([undefined, null, '', 'HALF_DONE', 'toString'])('uses NOT_RUN for a missing or unknown value (%s)', (raw) => {
    // Act + Assert
    expect(toStepStatus(raw)).toBe('NOT_RUN')
  })
})
