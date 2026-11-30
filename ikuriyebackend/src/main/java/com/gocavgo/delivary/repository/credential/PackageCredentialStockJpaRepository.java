package com.gocavgo.delivary.repository.credential;

import com.gocavgo.delivary.entity.credential.PackageCredentialStockEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface PackageCredentialStockJpaRepository
        extends JpaRepository<PackageCredentialStockEntity, UUID> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from PackageCredentialStockEntity s where s.publicCodeHash = :hash")
    Optional<PackageCredentialStockEntity> findByPublicCodeHashForUpdate(@Param("hash") String hash);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from PackageCredentialStockEntity s where s.credentialHash = :hash")
    Optional<PackageCredentialStockEntity> findByCredentialHashForUpdate(@Param("hash") String hash);

    @Query("select s from PackageCredentialStockEntity s where s.publicCodeHash = :hash")
    Optional<PackageCredentialStockEntity> findByPublicCodeHash(@Param("hash") String hash);

    @Query("select s from PackageCredentialStockEntity s where s.credentialHash = :hash")
    Optional<PackageCredentialStockEntity> findByCredentialHash(@Param("hash") String hash);

    @Query("select s from PackageCredentialStockEntity s where s.nexidCredentialIdHash = :hash")
    Optional<PackageCredentialStockEntity> findByNexidCredentialIdHash(@Param("hash") String hash);

    @Query("select s from PackageCredentialStockEntity s where s.nexidRef = :ref")
    Optional<PackageCredentialStockEntity> findByNexidRef(@Param("ref") String ref);

    boolean existsByPackageId(UUID packageId);

    @Query("select s from PackageCredentialStockEntity s where s.packageId = :packageId")
    Optional<PackageCredentialStockEntity> findByPackageId(@Param("packageId") UUID packageId);
}
