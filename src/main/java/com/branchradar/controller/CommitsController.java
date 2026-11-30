package com.branchradar.controller;

import com.branchradar.client.GitLabClient;
import com.branchradar.client.GitLabException;
import com.branchradar.config.GitLabProperties;
import com.branchradar.service.BranchService;
import com.branchradar.service.CommitSearchService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 브랜치별 커밋 내역 화면. 조회 전용이며 GitLab Commits API 를 페이지 단위로 호출한다.
 * q 가 있으면 메시지·작성자·SHA 로 검색한다 ({@link CommitSearchService}).
 */
@Controller
public class CommitsController {

    static final int PER_PAGE = 50;
    private static final Pattern SHA = Pattern.compile("[0-9a-fA-F]{7,64}");

    private final BranchService branchService;
    private final CommitSearchService searchService;
    private final GitLabClient client;
    private final GitLabProperties properties;

    public CommitsController(BranchService branchService, CommitSearchService searchService,
                             GitLabClient client, GitLabProperties properties) {
        this.branchService = branchService;
        this.searchService = searchService;
        this.client = client;
        this.properties = properties;
    }

    /** branch 가 없으면 기준 브랜치, "*" 면 저장소 전체를 보여준다. */
    @GetMapping("/commits")
    public String commits(@RequestParam(required = false) String branch,
                          @RequestParam(required = false) String q,
                          @RequestParam(defaultValue = "1") int page,
                          Model model) {
        String name = branch == null || branch.isBlank() ? properties.branch().base() : branch.trim();
        String query = q == null ? "" : q.trim();
        int current = Math.max(1, page);
        model.addAttribute("branch", name);
        model.addAttribute("all", CommitSearchService.ALL_BRANCHES.equals(name));
        model.addAttribute("q", query);
        model.addAttribute("page", current);
        model.addAttribute("perPage", PER_PAGE);
        model.addAttribute("tokenConfigured", properties.gitlab().hasToken());
        try {
            GitLabClient.Project project = client.getProject();
            model.addAttribute("projectName", project.name());
            model.addAttribute("projectWebUrl", project.webUrl());
            model.addAttribute("branchNames", branchService.branchNames());
            if (query.isEmpty()) {
                model.addAttribute("commits", searchService.list(name, current, PER_PAGE));
            } else {
                model.addAttribute("search", searchService.search(name, query));
            }
        } catch (GitLabException e) {
            model.addAttribute("error", e.getMessage());
        }
        return "commits";
    }

    /**
     * 커밋을 포함하는 브랜치 (기준 브랜치가 맨 앞, 나머지는 이름순).
     * 커밋마다 GitLab 호출이 필요하므로 화면에 보이는 행만 app.js 가 나중에 조회한다.
     */
    @GetMapping("/api/commits/{sha}/branches")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> branches(@PathVariable String sha) {
        if (!SHA.matcher(sha).matches()) {
            return ResponseEntity.badRequest().body(Map.of("error", "커밋 SHA 형식이 아닙니다."));
        }
        try {
            GitLabClient.Paged<GitLabClient.Ref> refs = client.commitBranches(sha);
            String base = properties.branch().base();
            List<String> names = refs.items().stream()
                    .map(GitLabClient.Ref::name)
                    .sorted(Comparator.comparing((String n) -> !n.equals(base)).thenComparing(Comparator.naturalOrder()))
                    .toList();
            return ResponseEntity.ok(Map.of("branches", names, "complete", refs.complete()));
        } catch (GitLabException e) {
            HttpStatus status = e.getStatus() == 404 ? HttpStatus.NOT_FOUND : HttpStatus.BAD_GATEWAY;
            return ResponseEntity.status(status).body(Map.of("error", e.getMessage()));
        }
    }
}
