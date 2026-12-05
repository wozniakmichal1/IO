package pl.eduevent.attendance.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import pl.eduevent.attendance.model.AttendanceQrCode;

import java.util.Optional;
import java.util.UUID;

public interface QrCodeRepository extends JpaRepository<AttendanceQrCode, UUID> {
    Optional<AttendanceQrCode> findByToken(String token);
}
