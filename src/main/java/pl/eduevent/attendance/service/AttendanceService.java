package pl.eduevent.attendance.service;

import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import pl.eduevent.attendance.api.IAttendanceService;
import pl.eduevent.attendance.dto.AttendanceList;
import pl.eduevent.attendance.dto.AttendanceListEntry;
import pl.eduevent.attendance.dto.ParticipationHistoryEntry;
import pl.eduevent.attendance.dto.QrCodeView;
import pl.eduevent.attendance.integration.AttendanceRegistrationClient;
import pl.eduevent.attendance.integration.AttendanceUserClient;
import pl.eduevent.attendance.model.Attendance;
import pl.eduevent.attendance.model.AttendanceQrCode;
import pl.eduevent.attendance.model.AttendanceStatus;
import pl.eduevent.attendance.repository.AttendanceRepository;
import pl.eduevent.attendance.repository.QrCodeRepository;
import pl.eduevent.event.api.EventModuleApi;
import pl.eduevent.event.dto.EventResponse;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AttendanceService implements IAttendanceService {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final AttendanceRepository attendanceRepository;
    private final AttendanceUserClient attendanceUserClient;
    private final QrCodeRepository qrCodeRepository;
    private final AttendanceRegistrationClient attendanceRegistrationClient;
    private final EventModuleApi eventModuleApi;
    private final Clock clock;

    private record EventAttendanceData(
            List<UUID> participantIds,
            Map<UUID, AttendanceStatus> statuses
    ) {
    }

    private EventAttendanceData loadAttendanceData(UUID eventId) {
        requireEventOwnerRole(eventId);
        List<UUID> participantIds = attendanceRegistrationClient.findConfirmedParticipantIds(eventId);
        if (participantIds.isEmpty()) {
            return new EventAttendanceData(List.of(), Map.of());
        }

        return new EventAttendanceData(participantIds, findAttendanceStatuses(eventId));
    }

    @Override
    public List<AttendanceListEntry> getAttendanceList(UUID eventId) {
        EventAttendanceData data = loadAttendanceData(eventId);
        if (data.participantIds().isEmpty()) {
            return List.of();
        }
        Map<UUID, String> displayNames = attendanceUserClient.getDisplayNames(Set.copyOf(data.participantIds()));

        return data.participantIds().stream()
                .map(id -> new AttendanceListEntry(
                        id,
                        displayNames.getOrDefault(id, id.toString()),
                        data.statuses().getOrDefault(id, AttendanceStatus.NIEOZNACZONA)))
                .toList();
    }

    @Override
    @Transactional
    public void markAttendance(UUID eventId, UUID participantId, AttendanceStatus status) {
        UUID organizerId = requireEventOwnerRole(eventId);
        if (status != AttendanceStatus.OBECNY && status != AttendanceStatus.NIEOBECNY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Wybierz status OBECNY lub NIEOBECNY.");
        }
        if (!attendanceRegistrationClient.lockConfirmedRegistration(eventId, participantId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Uczestnik nie jest na liście głównej wydarzenia.");
        }

        Attendance attendance = attendanceRepository.findByEventAndParticipant(eventId, participantId)
                .orElseGet(() -> new Attendance(eventId, participantId));
        attendance.changeStatus(status, organizerId, clock.instant());
        attendance.setConfirmationMethod("MANUAL");
        attendanceRepository.save(attendance);
    }

    private UUID requireEventOwnerRole(UUID eventId) {
        UUID userId = attendanceUserClient.getCurrentUserId()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Zaloguj się."));
        if (!attendanceUserClient.isOrganizer() && !attendanceUserClient.isAdmin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Wymagana jest rola organizatora lub administratora.");
        }
        EventResponse event = eventModuleApi.findEventById(eventId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Nie znaleziono wydarzenia."));
        if (!userId.equals(event.organizerId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Dostęp ma wyłącznie właściciel wydarzenia.");
        }
        return userId;
    }

    @Override
    @Transactional
    public QrCodeView generateQrCode(@NonNull UUID eventId, @NonNull LocalDateTime expiresAt) {
        requireEventOwnerRole(eventId);
        if (!expiresAt.isAfter(LocalDateTime.now(clock))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Czas zakończenia jest przeszły");
        }
        String token = generateToken();
        AttendanceQrCode code = new AttendanceQrCode(eventId, token, LocalDateTime.now(clock));
        code.setExpiresAt(expiresAt);
        AttendanceQrCode saved = qrCodeRepository.save(code);
        return new QrCodeView(saved.getEventID(), saved.getToken(), saved.getExpiresAt());
    }

    private String generateToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Override
    @Transactional
    public void confirmAttendance(String token) {
        UUID participantId = attendanceUserClient.getCurrentUserId()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Zaloguj się"));
        AttendanceQrCode code = qrCodeRepository.findByToken(token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Nieprawidłowy kod QR"));
        if (!code.isValidAt(LocalDateTime.now(clock))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Token jest nieważny");
        }
        if (!attendanceRegistrationClient.lockConfirmedRegistration(code.getEventID(), participantId)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Uczestnik nie jest na liście głównej wydarzenia.");
        }
        Attendance attendance = attendanceRepository.findByEventAndParticipant(code.getEventID(), participantId)
                .orElseGet(() -> new Attendance(code.getEventID(), participantId));
        attendance.changeStatus(AttendanceStatus.OBECNY, participantId, clock.instant());
        attendance.setConfirmationMethod("QR");
        attendanceRepository.save(attendance);
    }

    @Override
    public AttendanceList getSummary(UUID eventId) {
        requireEventOwnerRole(eventId);
        List<UUID> participantIds = attendanceRegistrationClient.findConfirmedParticipantIds(eventId);
        int participantsCount = participantIds.size();
        if (participantsCount == 0) {
            return new AttendanceList(eventId, 0, 0, 0, 0, null);
        }

        Map<UUID, AttendanceStatus> statuses = findAttendanceStatuses(eventId);
        int presentCount = 0;
        int absentCount = 0;
        for (UUID participantId : participantIds) {
            AttendanceStatus status = statuses.get(participantId);
            if (status == AttendanceStatus.OBECNY) {
                presentCount++;
            } else if (status == AttendanceStatus.NIEOBECNY) {
                absentCount++;
            }
        }

        int unmarkedCount = participantsCount - presentCount - absentCount;
        float attendancePercentage = 100f * presentCount / participantsCount;
        return new AttendanceList(eventId, participantsCount, presentCount, absentCount, unmarkedCount, attendancePercentage);
    }

    @Override
    public List<ParticipationHistoryEntry> getOwnHistory() {
        UUID id = attendanceUserClient.getCurrentUserId()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Zaloguj się."));
        List<Attendance> attendanceList = attendanceRepository.findByParticipantId(id);
        if (attendanceList.isEmpty()) {
            return List.of();
        }
        return attendanceList.stream().map(
                entry -> {
                    EventResponse event = eventModuleApi.findEventById(entry.getEventId())
                            .orElse(null);

                    String title = event != null ? event.title() : "Nieznane wydarzenie";
                    LocalDateTime eventDate = event != null ? LocalDateTime.of(event.date(), event.time()) : null;
                    return new ParticipationHistoryEntry(
                            entry.getEventId(),
                            title, eventDate,
                            entry.getStatus()
                    );
                }
        ).toList();
    }

    private Map<UUID, AttendanceStatus> findAttendanceStatuses(UUID eventId) {
        return attendanceRepository.findByEventId(eventId).stream()
                .collect(Collectors.toMap(Attendance::getParticipantId, Attendance::getStatus));
    }
}
