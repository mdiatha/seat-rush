package com.seatrush.event;

import java.net.URI;
import java.time.Instant;
import java.util.List;

import com.seatrush.event.EventService.EventSummary;
import com.seatrush.event.EventService.SeatView;
import com.seatrush.event.EventService.SectionSpec;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/events")
class EventController {

    record SectionRequest(@NotBlank @Size(max = 32) String name,
                          @Min(1) @Max(200) int rows,
                          @Min(1) @Max(200) int seatsPerRow) {
    }

    record CreateEventRequest(@NotBlank @Size(max = 200) String name,
                              @NotNull Instant startsAt,
                              @NotEmpty @Size(max = 20) List<@Valid SectionRequest> sections) {
    }

    private final EventService events;
    private final EventAvailabilityCache availability;

    EventController(EventService events, EventAvailabilityCache availability) {
        this.events = events;
        this.availability = availability;
    }

    /**
     * POST /api/events
     * {"name": "Leafs vs Habs", "startsAt": "2027-02-01T00:00:00Z",
     *  "sections": [{"name": "101", "rows": 20, "seatsPerRow": 25}]}
     */
    @PostMapping
    ResponseEntity<EventSummary> create(@Valid @RequestBody CreateEventRequest request) {
        List<SectionSpec> sections = request.sections().stream()
                .map(s -> new SectionSpec(s.name(), s.rows(), s.seatsPerRow()))
                .toList();
        EventSummary created = events.create(request.name(), request.startsAt(), sections);
        return ResponseEntity.created(URI.create("/api/events/" + created.id())).body(created);
    }

    /** GET /api/events/{id}: seat counts by effective status (cached for a couple of seconds). */
    @GetMapping("/{id}")
    EventSummary get(@PathVariable long id) {
        return availability.summary(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Event " + id + " not found"));
    }

    /** GET /api/events/{id}/seats?available=true&limit=100 */
    @GetMapping("/{id}/seats")
    List<SeatView> seats(@PathVariable long id,
                         @RequestParam(defaultValue = "false") boolean available,
                         @RequestParam(defaultValue = "100") int limit) {
        if (availability.summary(id).isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Event " + id + " not found");
        }
        return events.seats(id, available, Math.clamp(limit, 1, 1000));
    }
}
