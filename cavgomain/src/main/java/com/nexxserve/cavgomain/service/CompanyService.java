package com.nexxserve.cavgomain.service;

import com.nexxserve.cavgomain.dto.request.CompanyRequestDto;
import com.nexxserve.cavgomain.dto.response.CompanyResponseDto;
import com.nexxserve.cavgomain.entity.Company;
import com.nexxserve.cavgomain.entity.Office;
import com.nexxserve.cavgomain.entity.Vehicle;
import com.nexxserve.cavgomain.enums.CompanyStatus;
import com.nexxserve.cavgomain.repository.CompanyAccessRequestRepository;
import com.nexxserve.cavgomain.repository.CompanyAdminAccessRequestRepository;
import com.nexxserve.cavgomain.repository.CompanyRepository;
import com.nexxserve.cavgomain.repository.CompanyUserRepository;
import com.nexxserve.cavgomain.repository.DriverRequestRepository;
import com.nexxserve.cavgomain.repository.OfficeRepository;
import com.nexxserve.cavgomain.repository.VehicleLocationRepository;
import com.nexxserve.cavgomain.repository.VehicleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional
public class CompanyService {

    private final CompanyRepository companyRepository;
    private final OfficeRepository officeRepository;
    private final CompanyUserRepository companyUserRepository;
    private final VehicleRepository vehicleRepository;
    private final VehicleLocationRepository vehicleLocationRepository;
    private final CompanyAccessRequestRepository companyAccessRequestRepository;
    private final CompanyAdminAccessRequestRepository companyAdminAccessRequestRepository;
    private final DriverRequestRepository driverRequestRepository;

    public CompanyResponseDto createCompany(CompanyRequestDto company) {
        if (companyRepository.existsByCompanyName(company.getCompanyName())) {
            throw new IllegalArgumentException("Company code already exists");
        }
        Company newCompany = company.toEntity();
        newCompany.setCompanyCode(generateCompanyCode(newCompany.getCompanyName()));
        return CompanyResponseDto.fromEntity(companyRepository.save(newCompany));
    }

    private String generateCompanyCode(String companyName) {
        String name = companyName.replaceAll("[^A-Za-z]", "").toUpperCase();
        StringBuilder code = new StringBuilder();
        for (char c : name.toCharArray()) {
            if ("AEIOU".indexOf(c) == -1) {
                code.append(c);
                if (code.length() == 2) break;
            }
        }
        while (code.length() < 2) code.append('X');
        String digits;
        do {
            digits = String.format("%03d", (int)(Math.random() * 1000));
        } while (companyRepository.existsByCompanyCode(code + digits));
        return code + digits;
    }

    public CompanyResponseDto updateCompany(Long id, CompanyRequestDto company) {
        Company existingCompany = companyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Company not found with id: " + id));
        existingCompany.setCompanyName(company.getCompanyName());
        existingCompany.setEmail(company.getEmail());
        existingCompany.setPhone(company.getPhone());
        existingCompany.setAddress(company.getAddress());
        existingCompany.setCity(company.getCity());
        if (company.getStatus() != null) {
            existingCompany.setStatus(company.getStatus());
        }
        return CompanyResponseDto.fromEntity(companyRepository.save(existingCompany));
    }

    public CompanyResponseDto updateCompanyStatus(Long id, CompanyStatus status) {
        Company company = companyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Company not found with id: " + id));
        company.setStatus(status);
        return CompanyResponseDto.fromEntity(companyRepository.save(company));
    }

    @Transactional(readOnly = true)
    public CompanyResponseDto findById(Long id) {
        Company company = companyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Company not found with id: " + id));
        return CompanyResponseDto.fromEntity(company);
    }

    @Transactional(readOnly = true)
    public CompanyResponseDto findByCompanyCode(String code) {
        Company company = companyRepository.findByCompanyCode(code)
                .orElseThrow(() -> new IllegalArgumentException("Company not found with code: " + code));
        return CompanyResponseDto.fromEntity(company);
    }

    @Transactional(readOnly = true)
    public List<CompanyResponseDto> findAll(LocalDateTime timeLimit) {
        List<Company> companies;
        if (timeLimit != null) {
            companies = companyRepository.findAllAfterTime(timeLimit);
        } else {
            // Use a very old date to get all records
            companies = companyRepository.findAllAfterTime(LocalDateTime.of(1970, 1, 1, 0, 0));
        }
        return companies.stream()
                .map(CompanyResponseDto::fromEntity)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<CompanyResponseDto> findByStatus(CompanyStatus status) {
        return companyRepository.findByStatus(status).stream()
                .map(CompanyResponseDto::fromEntity)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<CompanyResponseDto> searchByName(String name) {
        return companyRepository.findByCompanyNameContainingIgnoreCase(name).stream()
                .map(CompanyResponseDto::fromEntity)
                .toList();
    }

    /**
     * Deletes a company and its records for good. Only a suspended company can
     * be deleted, so a live company cannot be removed by one click.
     */
    public void deleteCompany(Long id) {
        Company company = companyRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Company not found with id: " + id));
        if (company.getStatus() != CompanyStatus.SUSPENDED) {
            throw new IllegalArgumentException("Suspend the company first. Only a suspended company can be deleted.");
        }

        List<Office> offices = officeRepository.findByParentCompanyId(id);

        deleteCompanyRecords(id);
        for (Office office : offices) {
            deleteCompanyRecords(office.getId());
        }

        officeRepository.deleteAll(offices);
        companyRepository.delete(company);
    }

    /** Removes the rows that point at one company, so its row can go. */
    private void deleteCompanyRecords(Long companyId) {
        companyAccessRequestRepository.deleteAll(
                companyAccessRequestRepository.findByCompanyIdOrderByCreatedAtDesc(companyId));
        companyAdminAccessRequestRepository.deleteAll(
                companyAdminAccessRequestRepository.findByCompanyId(companyId));
        driverRequestRepository.deleteAll(driverRequestRepository.findByCompanyId(companyId));

        for (Vehicle vehicle : vehicleRepository.findByCompanyId(companyId)) {
            vehicleLocationRepository.deleteByVehicleId(vehicle.getId());
            // The vehicle cascade removes its assignments and its settings.
            vehicleRepository.delete(vehicle);
        }

        companyUserRepository.deleteAll(companyUserRepository.findByCompanyId(companyId));
    }
}
