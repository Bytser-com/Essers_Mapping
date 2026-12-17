package be.essers.services.versioncontrol.controller;

import be.essers.services.versioncontrol.domain.dto.ActiveHistoryEntry;
import be.essers.services.versioncontrol.domain.dto.MappingPackageOverviewDto;
import be.essers.services.versioncontrol.domain.dto.PackageVersionDetailDto;
import be.essers.services.versioncontrol.domain.dto.PackageVersionDto;
import be.essers.services.versioncontrol.domain.dto.SetActivePackageRequest;
import be.essers.services.versioncontrol.security.AuthenticatedUserExtractor;
import be.essers.services.versioncontrol.service.PackageStorageService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/packages")
public class PackageController {

    private static final int MAX_LENGTH = 20;
    private static final String COMPANY = "company";
    private static final String PACKAGE_TYPE = "packageType";
    private static final String VERSION = "version";
    private final PackageStorageService packageStorageService;

    public PackageController(PackageStorageService packageStorageService) {
        this.packageStorageService = packageStorageService;
    }

    @GetMapping
    public ResponseEntity<List<MappingPackageOverviewDto>> getPackages(
            @RequestParam(required = false) String company
    ) {
        if (company != null) {
            validateParam(COMPANY, company);
        }
        List<MappingPackageOverviewDto> packages = packageStorageService.listPackages(company);
        return ResponseEntity.ok(packages);
    }

    @GetMapping("/versions")
    public ResponseEntity<List<PackageVersionDto>> getVersions(
            @RequestParam String company,
            @RequestParam String packageType
    ) {
        validateParam(COMPANY, company);
        validateParam(PACKAGE_TYPE, packageType);
        return ResponseEntity.ok(packageStorageService.listVersions(company, packageType));
    }

    @GetMapping("/active/history")
    public ResponseEntity<List<ActiveHistoryEntry>> getActivationHistory(
            @RequestParam String company,
            @RequestParam String packageType
    ) {
        validateParam(COMPANY, company);
        validateParam(PACKAGE_TYPE, packageType);
        return ResponseEntity.ok(packageStorageService.listActivationHistory(company, packageType));
    }

    @GetMapping("/versions/changes")
    public ResponseEntity<PackageVersionDetailDto> getVersionChanges(
            @RequestParam String company,
            @RequestParam String packageType,
            @RequestParam String version
    ) {
        validateParam(COMPANY, company);
        validateParam(PACKAGE_TYPE, packageType);
        validateParam(VERSION, version);
        return ResponseEntity.ok(packageStorageService.getVersionChanges(company, packageType, version));
    }

    @PutMapping("/active")
    public ResponseEntity<MappingPackageOverviewDto> setActivePackage(
            @RequestParam(required = false) String company,
            @RequestParam(required = false) String packageType,
            @RequestParam(required = false) String version,
            @RequestParam(required = false) String user,
            @RequestBody(required = false) SetActivePackageRequest request
    ) {
        String effectiveCompany = request != null && request.company() != null ? request.company() : company;
        String effectiveType = request != null && request.packageType() != null ? request.packageType() : packageType;
        String effectiveVersion = request != null && request.version() != null ? request.version() : version;
        String jwtUser = AuthenticatedUserExtractor.extractCurrentDisplayName();
        String fallbackUser = request != null && request.user() != null ? request.user() : user;
        String effectiveUser = jwtUser != null ? jwtUser : fallbackUser;

        validateParam(COMPANY, effectiveCompany);
        validateParam(PACKAGE_TYPE, effectiveType);
        validateParam(VERSION, effectiveVersion);

        MappingPackageOverviewDto updated = packageStorageService.setActivePackage(
                effectiveCompany, effectiveType, effectiveVersion, effectiveUser
        );
        return ResponseEntity.ok(updated);
    }

    private void validateParam(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " parameter must not be empty");
        }
        if (value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(name + " parameter must not exceed " + MAX_LENGTH + " characters");
        }
    }
}
