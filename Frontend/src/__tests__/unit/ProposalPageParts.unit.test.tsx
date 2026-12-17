// Parts of the proposal page (task 305): the summary cards, the mappings table and the role label
import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { roleLabel } from '../../auth/roleLabel'
import ProposalMappingTable from '../../components/ProposalMappingTable'
import ProposalSummaryCards from '../../components/ProposalSummaryCards'
import { t } from '../../i18n'
import type { Mapping, Proposal } from '../../types/proposal'

function proposal(extra: Partial<Proposal> = {}): Proposal {
  return { klant: 'Brunos', versie: 2, status: 'In review', proposalType: 'inbound', geupload: '2026-12-17T10:00:00', mappings: [], ...extra }
}

const MAPPINGS: Mapping[] = [
  { id: '1', bronveld: '/Order/Id', doelveld: '/IDOC/DOCNUM', zekerheid: 92, opmerking: 'Zelfde naam' },
  { id: '2', bronveld: '/Order/Date', doelveld: '/IDOC/CREDAT', zekerheid: 64, opmerking: null },
  { id: '3', bronveld: null, doelveld: '/IDOC/PARTNER', zekerheid: 20, opmerking: 'Geen bron gevonden' },
  { id: '4', bronveld: '/Order/Note', doelveld: '/IDOC/TEXT', zekerheid: null, opmerking: null },
]

describe('ProposalSummaryCards', () => {
  it('shows the counts and marks the fields that still need a source in red', () => {
    render(<ProposalSummaryCards proposal={proposal()} totalMappings={4} matchedCount={3} reviewCount={1} />)

    expect(screen.getByText('4')).toBeInTheDocument()
    expect(screen.getByText('1')).toHaveClass('text-red')
  })

  it('shows the last change as day/month/year with the time and who made it', () => {
    render(
      <ProposalSummaryCards
        proposal={proposal({ updatedDate: '2026-12-17', updatedTime: '14:32:10', createdBy: 'Analist A' })}
        totalMappings={0}
        matchedCount={0}
        reviewCount={0}
      />,
    )

    expect(screen.getByText('17/12/2026 14:32')).toBeInTheDocument()
    expect(screen.getByText('Door: Analist A')).toBeInTheDocument()
  })

  it('shows "—" without a change and keeps an unexpected date as it is', () => {
    const { rerender } = render(<ProposalSummaryCards proposal={proposal()} totalMappings={0} matchedCount={0} reviewCount={0} />)
    expect(screen.getByTitle('Niet bijgewerkt')).toHaveTextContent('—')

    rerender(<ProposalSummaryCards proposal={proposal({ updatedDate: 'vandaag' })} totalMappings={0} matchedCount={0} reviewCount={0} />)
    expect(screen.getByTitle('vandaag')).toHaveTextContent('vandaag')
  })

  it('shows both steps of the REVIEW card, with a failed step in red', () => {
    render(
      <ProposalSummaryCards
        proposal={proposal({ reviewStatus: 'SUCCEEDED', conversionStatus: 'FAILED' })}
        totalMappings={0}
        matchedCount={0}
        reviewCount={0}
      />,
    )

    const review = screen.getByLabelText('Review')
    expect(within(review).getByText('Geslaagd')).not.toHaveClass('text-red')
    expect(within(review).getByText('Mislukt')).toHaveClass('text-red')
  })
})

describe('ProposalMappingTable', () => {
  it('shows every mapping, with REVIEW_REQUIRED when there is no source field', () => {
    render(<ProposalMappingTable mappings={MAPPINGS} reviewCount={1} />)

    expect(screen.getAllByRole('row')).toHaveLength(5)
    expect(screen.getByText('REVIEW_REQUIRED')).toBeInTheDocument()
  })

  it('colours the certainty: dark from 80%, grey from 50%, red below, "—" without a value', () => {
    render(<ProposalMappingTable mappings={MAPPINGS} reviewCount={1} />)

    const bar = (value: number) => screen.getByTitle(`Betrouwbaarheid: ${value}%`).querySelector('span span')
    expect(bar(92)).toHaveClass('bg-anthracite')
    expect(bar(64)).toHaveClass('bg-mid-grey')
    expect(bar(20)).toHaveClass('bg-red')
    const noValueRow = screen.getByText('/IDOC/TEXT').closest('tr') as HTMLElement
    expect(within(noValueRow).getAllByText('—').length).toBeGreaterThan(0)
  })

  it('searches in source field, target field and comment, not case-sensitive', async () => {
    render(<ProposalMappingTable mappings={MAPPINGS} reviewCount={1} />)
    const search = screen.getByRole('searchbox', { name: 'Zoek in velden' })

    await userEvent.type(search, 'GEEN BRON')
    expect(screen.getAllByRole('row')).toHaveLength(2)
    expect(screen.getByText('/IDOC/PARTNER')).toBeInTheDocument()

    await userEvent.clear(search)
    await userEvent.type(search, 'xyz')
    expect(screen.getByText('Geen velden gevonden die voldoen aan de zoekcriteria.')).toBeInTheDocument()
  })

  it('filters on the fields without a source and switches back to all fields', async () => {
    render(<ProposalMappingTable mappings={MAPPINGS} reviewCount={1} />)

    await userEvent.click(screen.getByRole('button', { name: 'Alleen vereist nazicht (1)' }))
    expect(screen.getAllByRole('row')).toHaveLength(2)

    await userEvent.click(screen.getByRole('button', { name: 'Toon alle velden' }))
    expect(screen.getAllByRole('row')).toHaveLength(5)
  })

  it('hides the filter when every field has a source', () => {
    render(<ProposalMappingTable mappings={MAPPINGS.slice(0, 2)} reviewCount={0} />)

    expect(screen.queryByRole('button', { name: /vereist nazicht/ })).not.toBeInTheDocument()
  })
})

describe('roleLabel', () => {
  it('translates the known Keycloak roles, also in another case', () => {
    expect(roleLabel('analyst', t)).toBe('Analist')
    expect(roleLabel('ADMIN', t)).toBe('Beheerder')
  })

  it('shows an unknown role as it is and "Geen rol" without a role', () => {
    expect(roleLabel('auditor', t)).toBe('auditor')
    expect(roleLabel(null, t)).toBe('Geen rol')
    expect(roleLabel(undefined, t)).toBe('Geen rol')
  })
})
