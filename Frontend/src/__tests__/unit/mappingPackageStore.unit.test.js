import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useMappingPackageStore } from '../../stores/mappingPackageStore'
import { fetchPackages, fetchPackageVersions, fetchVersionChanges, setActivePackage } from '../../services/mappingPackageOverviewService'

vi.mock('../../services/mappingPackageOverviewService')

const PACKAGES = [
    { company: 'brevalis', latestVersion: 'v1', createdAt: '2025-07-15T12:00:00Z', createdBy: 'analist_b', customerName: 'Brevalis', packageType: 'outbound' },
    { company: 'nouryon', latestVersion: 'v2', createdAt: '2026-11-12T10:00:00Z', createdBy: 'analist_a', customerName: 'Nouryon', packageType: 'inbound' },
    { company: 'nouryon', latestVersion: 'v1', createdAt: '2026-10-02T10:00:00Z', createdBy: 'analist_a', customerName: 'Nouryon', packageType: 'outbound' },
]

const VERSIONS = [
    { version: 'v3', createdAt: '2026-11-12T10:00:00Z', createdBy: 'analist_a', description: '2 mappings gewijzigd', isActive: false },
    { version: 'v2', createdAt: '2026-10-02T10:00:00Z', createdBy: 'analist_b', description: '1 mapping toegevoegd', isActive: true },
    { version: 'v1', createdAt: '2026-09-29T09:30:00Z', createdBy: 'analist_a', description: 'Eerste versie', isActive: false },
]

// One version with its changes compared to the previous version (user story 62)
const VERSION_DETAIL = {
    version: 'v3',
    isActive: false,
    createdAt: '2026-11-12T10:00:00',
    createdBy: 'analist_a',
    description: '2 mappings gewijzigd',
    previousVersion: 'v2',
    changes: [
        { mapping: 'Order/Klant/Naam', oldValue: '/order/customer/name', newValue: '/order/client/name' },
        { mapping: 'Order/Referentie', oldValue: null, newValue: '/order/reference' },
    ],
}

// The package as the backend returns it after v1 became the active version (user story 317)
const ACTIVATED_PACKAGE = {
    ...PACKAGES[1],
    activeVersion: 'v1',
    activeUpdatedAt: '2026-11-20T22:00:00',
    activeUpdatedBy: 'analist_test',
}

describe('mappingPackageStore', () => {
    beforeEach(() => {
        useMappingPackageStore.setState({
            packages: null,
            loading: false,
            error: null,
            versionDetail: null,
            versionDetailLoading: false,
            versionDetailError: null,
            activateError: null,
        })
        vi.clearAllMocks()
    })

    it('fetchPackages stores the list', async () => {
        // Arrange
        fetchPackages.mockResolvedValue(PACKAGES)

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toEqual(PACKAGES)
        expect(state.loading).toBe(false)
        expect(state.error).toBeNull()
    })

    it('fetches all packages when no company is given', async () => {
        // Arrange
        fetchPackages.mockResolvedValue(PACKAGES)

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        expect(fetchPackages).toHaveBeenCalledTimes(1)
        expect(fetchPackages).toHaveBeenCalledWith(undefined)
    })

    it('fetches only the packages of the given company', async () => {
        // Arrange
        const nouryon = PACKAGES.filter((p) => p.company === 'nouryon')
        fetchPackages.mockResolvedValue(nouryon)

        // Act
        await useMappingPackageStore.getState().fetchPackages('nouryon')

        // Assert
        expect(fetchPackages).toHaveBeenCalledWith('nouryon')
        expect(useMappingPackageStore.getState().packages).toEqual(nouryon)
    })

    it('keeps a company once per package type', async () => {
        // Arrange
        fetchPackages.mockResolvedValue(PACKAGES)

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        const types = useMappingPackageStore.getState().packages
            .filter((p) => p.company === 'nouryon')
            .map((p) => p.packageType)
        expect(types).toEqual(['inbound', 'outbound'])
    })

    it('stores an empty list when there are no packages', async () => {
        // Arrange
        fetchPackages.mockResolvedValue([])

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toEqual([])
        expect(state.error).toBeNull()
    })

    it('sets loading while fetching', async () => {
        // Arrange
        fetchPackages.mockResolvedValue(PACKAGES)

        // Act
        const promise = useMappingPackageStore.getState().fetchPackages()

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.loading).toBe(true)

        await promise
    })

    it('clears the previous error when fetching again', async () => {
        // Arrange
        useMappingPackageStore.setState({ error: 'down' })
        fetchPackages.mockResolvedValue(PACKAGES)

        // Act
        const promise = useMappingPackageStore.getState().fetchPackages()

        // Assert
        expect(useMappingPackageStore.getState().error).toBeNull()

        await promise
    })

    it('stores the error when fetching fails', async () => {
        // Arrange
        fetchPackages.mockRejectedValue(new Error('Loading mapping packages failed (HTTP 502)'))

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toBeNull()
        expect(state.loading).toBe(false)
        expect(state.error).toBe('Loading mapping packages failed (HTTP 502)')
    })

    it('clears the list that was shown when fetching fails', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: PACKAGES })
        fetchPackages.mockRejectedValue(new Error('down'))

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toBeNull()
        expect(state.error).toBe('down')
    })

    it('shows a general error when the failure is not an Error', async () => {
        // Arrange
        fetchPackages.mockRejectedValue('broken')

        // Act
        await useMappingPackageStore.getState().fetchPackages()

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.error).toBe('Onbekende fout')
        expect(state.loading).toBe(false)
    })

    //---

    it('fetchVersions stores the versions', async () => {
        // Arrange
        fetchPackageVersions.mockResolvedValue(VERSIONS)

        // Act
        await useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(fetchPackageVersions).toHaveBeenCalledWith('brevalis', 'inbound')
        expect(state.versions).toEqual(VERSIONS)
        expect(state.versionsLoading).toBe(false)
        expect(state.versionsError).toBeNull()
    })

    it('sets versionsLoading while fetching', async () => {
        // Arrange
        fetchPackageVersions.mockResolvedValue(VERSIONS)

        // Act
        const promise = useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versionsLoading).toBe(true)

        await promise
    })

    it('clears the previous versionsError when fetching again', async () => {
        // Arrange
        useMappingPackageStore.setState({ versionsError: 'down' })
        fetchPackageVersions.mockResolvedValue(VERSIONS)

        // Act
        const promise = useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        expect(useMappingPackageStore.getState().versionsError).toBeNull()

        await promise
    })

    it('stores the versionsError when fetching fails', async () => {
        // Arrange
        fetchPackageVersions.mockRejectedValue(new Error('Loading versions failed (HTTP 502)'))

        // Act
        await useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versions).toBeNull()
        expect(state.versionsLoading).toBe(false)
        expect(state.versionsError).toBe('Loading versions failed (HTTP 502)')
    })

    it('clears the version list that was shown when fetching fails', async () => {
        // Arrange
        useMappingPackageStore.setState({ versions: VERSIONS })
        fetchPackageVersions.mockRejectedValue(new Error('down'))

        // Act
        await useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versions).toBeNull()
        expect(state.versionsError).toBe('down')
    })

    it('shows a general versionsError when the failure is not an Error', async () => {
        // Arrange
        fetchPackageVersions.mockRejectedValue('broken')

        // Act
        await useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versionsError).toBe('Onbekende fout')
        expect(state.versionsLoading).toBe(false)
    })

    it('does not touch the overview when fetching versions fails', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: PACKAGES, loading: false, error: null })
        fetchPackageVersions.mockRejectedValue(new Error('down'))

        // Act
        await useMappingPackageStore.getState().fetchVersions('brevalis', 'inbound')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toEqual(PACKAGES)
        expect(state.error).toBeNull()
    })

    //----

    it('setActivePackage calls service and updates active package in memory', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: [...PACKAGES] })
        setActivePackage.mockResolvedValue(ACTIVATED_PACKAGE)

        // Act
        const result = await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v1', 'analist_test')

        // Assert
        expect(result).toBe(true)
        expect(setActivePackage).toHaveBeenCalledTimes(1)
        expect(setActivePackage).toHaveBeenCalledWith('nouryon', 'inbound', 'v1', 'analist_test')
        const state = useMappingPackageStore.getState()
        const updated = state.packages.find((p) => p.company === 'nouryon' && p.packageType === 'inbound')
        expect(updated.activeVersion).toBe('v1')
        expect(updated.activeUpdatedBy).toBe('analist_test')
        expect(state.activateError).toBeNull()
    })

    it('setActivePackage only replaces the package of the same company and package type', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: [...PACKAGES] })
        setActivePackage.mockResolvedValue(ACTIVATED_PACKAGE)

        // Act
        await useMappingPackageStore.getState().setActivePackage('NOURYON', 'Inbound', 'v1', 'analist_test')

        // Assert
        const packages = useMappingPackageStore.getState().packages
        expect(packages).toEqual([PACKAGES[0], ACTIVATED_PACKAGE, PACKAGES[2]])
    })

    it('setActivePackage returns true and leaves packages empty when the overview was not loaded', async () => {
        // Arrange
        setActivePackage.mockResolvedValue(ACTIVATED_PACKAGE)

        // Act
        const result = await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v1', 'analist_test')

        // Assert
        expect(result).toBe(true)
        expect(useMappingPackageStore.getState().packages).toBeNull()
    })

    it('setActivePackage loads the open version again when that version is activated', async () => {
        // Arrange
        useMappingPackageStore.setState({ versionDetail: VERSION_DETAIL })
        setActivePackage.mockResolvedValue({ ...ACTIVATED_PACKAGE, activeVersion: 'v3' })
        fetchVersionChanges.mockResolvedValue({ ...VERSION_DETAIL, isActive: true })

        // Act
        const result = await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v3')

        // Assert
        expect(result).toBe(true)
        expect(fetchVersionChanges).toHaveBeenCalledTimes(1)
        expect(fetchVersionChanges).toHaveBeenCalledWith('nouryon', 'inbound', 'v3')
        const state = useMappingPackageStore.getState()
        expect(state.versionDetail).toEqual({ ...VERSION_DETAIL, isActive: true })
        expect(state.versionDetailLoading).toBe(false)
    })

    it('setActivePackage does not load the open version again when another version is open', async () => {
        // Arrange
        const v2 = { ...VERSION_DETAIL, version: 'v2', previousVersion: 'v1' }
        useMappingPackageStore.setState({ versionDetail: v2 })
        setActivePackage.mockResolvedValue({ ...ACTIVATED_PACKAGE, activeVersion: 'v3' })

        // Act
        const result = await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v3')

        // Assert
        expect(result).toBe(true)
        expect(fetchVersionChanges).not.toHaveBeenCalled()
        expect(useMappingPackageStore.getState().versionDetail).toEqual(v2)
    })

    it('setActivePackage does not load a version when no version is open', async () => {
        // Arrange
        setActivePackage.mockResolvedValue({ ...ACTIVATED_PACKAGE, activeVersion: 'v3' })

        // Act
        await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v3')

        // Assert
        expect(fetchVersionChanges).not.toHaveBeenCalled()
        expect(useMappingPackageStore.getState().versionDetail).toBeNull()
    })

    it('setActivePackage returns false, stores activateError and leaves packages unchanged when it fails', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: [...PACKAGES], versionDetail: VERSION_DETAIL })
        setActivePackage.mockRejectedValue(new Error('Setting active package failed (HTTP 502)'))

        // Act
        const result = await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v3')

        // Assert
        expect(result).toBe(false)
        const state = useMappingPackageStore.getState()
        expect(state.activateError).toBe('Setting active package failed (HTTP 502)')
        expect(state.packages).toEqual(PACKAGES)
        expect(state.versionDetail).toEqual(VERSION_DETAIL)
        expect(fetchVersionChanges).not.toHaveBeenCalled()
    })

    it('setActivePackage shows a general activateError when the failure is not an Error', async () => {
        // Arrange
        setActivePackage.mockRejectedValue('broken')

        // Act
        const result = await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v3')

        // Assert
        expect(result).toBe(false)
        expect(useMappingPackageStore.getState().activateError).toBe('Onbekende fout')
    })

    it('setActivePackage clears the previous activateError when trying again', async () => {
        // Arrange
        useMappingPackageStore.setState({ activateError: 'down' })
        setActivePackage.mockResolvedValue(ACTIVATED_PACKAGE)

        // Act
        const promise = useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v1')

        // Assert
        expect(useMappingPackageStore.getState().activateError).toBeNull()

        expect(await promise).toBe(true)
        expect(useMappingPackageStore.getState().activateError).toBeNull()
    })

    it('setActivePackage does not touch the loading state or errors of the overview and the version history', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: PACKAGES, versions: VERSIONS, error: null, versionsError: null })
        setActivePackage.mockRejectedValue(new Error('down'))

        // Act
        await useMappingPackageStore.getState().setActivePackage('nouryon', 'inbound', 'v1')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versions).toEqual(VERSIONS)
        expect(state.loading).toBe(false)
        expect(state.error).toBeNull()
        expect(state.versionsError).toBeNull()
    })

    //----

    it('fetchVersionDetail stores the version with its changes', async () => {
        // Arrange
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versionDetail).toEqual(VERSION_DETAIL)
        expect(state.versionDetailLoading).toBe(false)
        expect(state.versionDetailError).toBeNull()
    })

    it('fetchVersionDetail asks the service for the company, package type and version', async () => {
        // Arrange
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        expect(fetchVersionChanges).toHaveBeenCalledTimes(1)
        expect(fetchVersionChanges).toHaveBeenCalledWith('brevalis', 'inbound', 'v3')
    })

    it('sets versionDetailLoading while fetching', async () => {
        // Arrange
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        const promise = useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        expect(useMappingPackageStore.getState().versionDetailLoading).toBe(true)

        await promise
        expect(useMappingPackageStore.getState().versionDetailLoading).toBe(false)
    })

    it('clears the previous versionDetailError when fetching again', async () => {
        // Arrange
        useMappingPackageStore.setState({ versionDetailError: 'down' })
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        const promise = useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        expect(useMappingPackageStore.getState().versionDetailError).toBeNull()

        await promise
    })

    it('clears a previous activateError', async () => {
        // Arrange
        useMappingPackageStore.setState({ activateError: 'HTTP 502' })
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        const promise = useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        expect(useMappingPackageStore.getState().activateError).toBeNull()

        await promise
        expect(useMappingPackageStore.getState().activateError).toBeNull()
    })

    it('clears the previous version as soon as another version starts loading', async () => {
        // Arrange
        useMappingPackageStore.setState({ versionDetail: { ...VERSION_DETAIL, version: 'v2' } })
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        const promise = useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        expect(useMappingPackageStore.getState().versionDetail).toBeNull()

        await promise
        expect(useMappingPackageStore.getState().versionDetail).toEqual(VERSION_DETAIL)
    })

    it('stores the versionDetailError when fetching fails', async () => {
        // Arrange
        fetchVersionChanges.mockRejectedValue(new Error('Loading version changes failed (HTTP 502)'))

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versionDetail).toBeNull()
        expect(state.versionDetailLoading).toBe(false)
        expect(state.versionDetailError).toBe('Loading version changes failed (HTTP 502)')
    })

    it('does not show the version that was shown before when fetching fails', async () => {
        // Arrange
        useMappingPackageStore.setState({ versionDetail: VERSION_DETAIL })
        fetchVersionChanges.mockRejectedValue(new Error('down'))

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v2')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versionDetail).toBeNull()
        expect(state.versionDetailError).toBe('down')
    })

    it('shows a general versionDetailError when the failure is not an Error', async () => {
        // Arrange
        fetchVersionChanges.mockRejectedValue('broken')

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.versionDetailError).toBe('Onbekende fout')
        expect(state.versionDetailLoading).toBe(false)
    })

    it('does not touch the overview or the version history when fetching a version', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: PACKAGES, versions: VERSIONS, versionsError: null })
        fetchVersionChanges.mockResolvedValue(VERSION_DETAIL)

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toEqual(PACKAGES)
        expect(state.versions).toEqual(VERSIONS)
        expect(state.versionsError).toBeNull()
        expect(fetchPackages).not.toHaveBeenCalled()
        expect(fetchPackageVersions).not.toHaveBeenCalled()
    })

    it('does not touch the overview or the version history when fetching a version fails', async () => {
        // Arrange
        useMappingPackageStore.setState({ packages: PACKAGES, versions: VERSIONS, error: null, versionsError: null })
        fetchVersionChanges.mockRejectedValue(new Error('down'))

        // Act
        await useMappingPackageStore.getState().fetchVersionDetail('brevalis', 'inbound', 'v3')

        // Assert
        const state = useMappingPackageStore.getState()
        expect(state.packages).toEqual(PACKAGES)
        expect(state.versions).toEqual(VERSIONS)
        expect(state.error).toBeNull()
        expect(state.versionsError).toBeNull()
    })
})
