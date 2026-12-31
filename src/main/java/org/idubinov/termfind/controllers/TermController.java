package org.idubinov.termfind.controllers;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.idubinov.termfind.api.SearchResponse;
import org.idubinov.termfind.service.SearchQueryService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/terms")
public class TermController {
    private final SearchQueryService search;

    public TermController(SearchQueryService search) {
        this.search = search;
    }

    @GetMapping("/search")
    public SearchResponse search(@RequestParam @NotBlank @Size(max = 200) String term,
                                 @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int page,
                                 @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return search.search(term, page, size);
    }
}
