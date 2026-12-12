package com.nexxserve.cavgomain.service;

import com.nexxserve.cavgomain.entity.Company;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CompanyServiceDeleteTest {

    @Mock
    private CompanyRepository companyRepository;
    @Mock
    private OfficeRepository officeRepository;
    @Mock
    private CompanyUserRepository companyUserRepository;
    @Mock
    private VehicleRepository vehicleRepository;
    @Mock
    private VehicleLocationRepository vehicleLocationRepository;
    @Mock
    private CompanyAccessRequestRepository companyAccessRequestRepository;
    @Mock
    private CompanyAdminAccessRequestRepository companyAdminAccessRequestRepository;
    @Mock
    private DriverRequestRepository driverRequestRepository;

    @InjectMocks
    private CompanyService companyService;

    private Company company(CompanyStatus status) {
        Company company = new Company();
        company.setId(7L);
        company.setCompanyName("Test Logistics");
        company.setCompanyCode("TL001");
        company.setStatus(status);
        return company;
    }

    @Test
    void refusesToDeleteAnActiveCompany() {
        when(companyRepository.findById(7L)).thenReturn(Optional.of(company(CompanyStatus.ACTIVE)));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> companyService.deleteCompany(7L));

        assertEquals("Suspend the company first. Only a suspended company can be deleted.", error.getMessage());
        verify(companyRepository, never()).delete(org.mockito.ArgumentMatchers.any());
        verify(companyUserRepository, never()).deleteAll(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    void deletesASuspendedCompanyWithItsRecords() {
        Company suspended = company(CompanyStatus.SUSPENDED);
        Vehicle vehicle = new Vehicle();
        vehicle.setId(11L);

        when(companyRepository.findById(7L)).thenReturn(Optional.of(suspended));
        when(officeRepository.findByParentCompanyId(7L)).thenReturn(List.of());
        when(companyAccessRequestRepository.findByCompanyIdOrderByCreatedAtDesc(7L)).thenReturn(List.of());
        when(companyAdminAccessRequestRepository.findByCompanyId(7L)).thenReturn(List.of());
        when(driverRequestRepository.findByCompanyId(7L)).thenReturn(List.of());
        when(vehicleRepository.findByCompanyId(7L)).thenReturn(List.of(vehicle));
        when(companyUserRepository.findByCompanyId(7L)).thenReturn(List.of());

        companyService.deleteCompany(7L);

        verify(vehicleLocationRepository).deleteByVehicleId(11L);
        verify(vehicleRepository).delete(vehicle);
        verify(companyRepository).delete(suspended);
    }
}
