package org.idubinov.termfind.controllers;

import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.idubinov.termfind.api.SearchResponse.Occurrence;
import org.idubinov.termfind.service.EntryService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.NoSuchElementException;

@RestController
@RequestMapping("/api/moderation")
@SecurityRequirement(name = "admin")
public class ModerationController {
    public record Pending(String term, int pending, List<Occurrence> results) {}
    public record Approval(long id, boolean approved) {}

    private final EntryService entries;

    public ModerationController(EntryService entries) {
        this.entries = entries;
    }

    @GetMapping("/pending")
    public Pending pending(@RequestParam @NotBlank @Size(max = 200) String term) {
        var items = entries.findNotApprovedEntriesByTerm(term).stream().map(Occurrence::from).toList();
        return new Pending(term, items.size(), items);
    }

    @PostMapping("/approve/{id}")
    public Approval approve(@PathVariable @Positive long id) {
        if (!entries.approveEntry(id)) {
            if (entries.findEntryWithBook(id).isEmpty()) throw new NoSuchElementException("Occurrence not found");
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Term has been finalized");
        }
        return new Approval(id, true);
    }
}
