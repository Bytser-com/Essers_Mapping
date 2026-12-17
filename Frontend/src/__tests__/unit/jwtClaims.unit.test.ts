import { describe, expect, it } from 'vitest'
import { extractAuthUser, parseJwtPayload } from '../../auth/jwtClaims'

function makeJwt(payload: Record<string, unknown>): string {
  const header = btoa(JSON.stringify({ alg: 'RS256', typ: 'JWT' }))
  const body = btoa(JSON.stringify(payload)).replaceAll('+', '-').replaceAll('/', '_').replaceAll('=', '')
  return `${header}.${body}.signature`
}

describe('jwtClaims', () => {
  it('parses a valid base64url JWT payload', () => {
    const token = makeJwt({
      sub: 'user-123',
      name: 'Robbe K.',
      preferred_username: 'robbe.k',
      realm_access: { roles: ['analyst'] },
    })

    const payload = parseJwtPayload(token)
    expect(payload?.sub).toBe('user-123')
    expect(payload?.name).toBe('Robbe K.')
    expect(payload?.realm_access?.roles).toEqual(['analyst'])
  })

  it('returns null for malformed or missing tokens', () => {
    expect(parseJwtPayload(null)).toBeNull()
    expect(parseJwtPayload('')).toBeNull()
    expect(parseJwtPayload('not-a-jwt')).toBeNull()
  })

  it('extracts an authorized analyst user from Keycloak realm_access roles', () => {
    const token = makeJwt({
      sub: 'user-1',
      name: 'Sofie Peeters',
      preferred_username: 'sofie.peeters',
      email: 'sofie.peeters@essers.com',
      realm_access: { roles: ['default-roles-essers-mapping', 'analyst'] },
    })

    const user = extractAuthUser(
      {
        access_token: token,
        profile: {
          sub: 'user-1',
          iss: 'http://localhost:8090/realms/essers-mapping',
          aud: 'essers-frontend',
          exp: 9999999999,
          iat: 1000000000,
          name: 'Sofie Peeters',
          preferred_username: 'sofie.peeters',
          email: 'sofie.peeters@essers.com',
        },
      },
      'analyst',
      'essers-frontend',
    )

    expect(user).toEqual({
      id: 'user-1',
      name: 'Sofie Peeters',
      username: 'sofie.peeters',
      email: 'sofie.peeters@essers.com',
      roles: ['default-roles-essers-mapping', 'analyst'],
      primaryRole: 'analyst',
      hasRequiredRole: true,
    })
  })

  it('marks user as unauthorized when required role is missing', () => {
    const token = makeJwt({
      sub: 'user-2',
      preferred_username: 'guest.user',
      realm_access: { roles: ['viewer'] },
    })

    const user = extractAuthUser(
      {
        access_token: token,
        profile: {
          sub: 'user-2',
          iss: 'http://localhost:8090/realms/essers-mapping',
          aud: 'essers-frontend',
          exp: 9999999999,
          iat: 1000000000,
          preferred_username: 'guest.user',
        },
      },
      'analyst',
      'essers-frontend',
    )

    expect(user.name).toBe('guest.user')
    expect(user.primaryRole).toBe('viewer')
    expect(user.hasRequiredRole).toBe(false)
  })
})
