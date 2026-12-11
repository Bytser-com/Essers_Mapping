// Location in the application (user story 319): sidebar levels and the page one level higher
import { describe, expect, it } from 'vitest'
import { currentLocation, parentPath } from '../../services/navigationTree'

describe('navigationTree (story 319)', () => {
  it('TC-319-02 gives the Version Control levels of a version page', () => {
    expect(currentLocation('/package-versions/nouryon/inbound/v2', '')).toEqual({
      section: 'version-control',
      levels: [
        { label: 'nouryon', to: '/version-control?klant=nouryon' },
        { label: 'inbound', to: '/package-versions/nouryon/inbound' },
        { label: 'Versie 2', to: '/package-versions/nouryon/inbound/v2' },
      ],
    })
  })

  it('TC-319-02 puts a proposal below Home, with the type when it is known', () => {
    expect(currentLocation('/proposals/brunos', '?proposalType=outbound').levels).toEqual([
      { label: 'brunos · outbound', to: '/proposals/brunos?proposalType=outbound' },
    ])
    expect(currentLocation('/proposals/brunos', '')).toEqual({
      section: 'home',
      levels: [{ label: 'brunos', to: '/proposals/brunos' }],
    })
  })

  it('TC-319-02 shows a malformed name as it is in the URL', () => {
    expect(currentLocation('/package-versions/%E0/inbound', '').levels[0]?.label).toBe('%E0')
  })

  it('TC-319-03 gives the page one level higher', () => {
    expect(parentPath('/package-versions/nouryon/inbound/v2', '')).toBe('/package-versions/nouryon/inbound')
    expect(parentPath('/package-versions/nouryon/inbound', '')).toBe('/version-control?klant=nouryon')
    expect(parentPath('/version-control', '?klant=nouryon')).toBe('/version-control')
    expect(parentPath('/version-control', '')).toBe('/')
    expect(parentPath('/proposals/brunos', '?proposalType=inbound')).toBe('/')
    expect(parentPath('/proposals/reset', '')).toBe('/')
  })

  it('TC-319-03 has nothing above Home or an unknown page', () => {
    expect(parentPath('/', '')).toBeNull()
    expect(parentPath('/onbekend', '')).toBeNull()
  })
})
