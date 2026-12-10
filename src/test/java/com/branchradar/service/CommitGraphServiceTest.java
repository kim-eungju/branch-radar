package com.branchradar.service;

import com.branchradar.client.GitLabClient;
import com.branchradar.service.CommitGraphService.Edge;
import com.branchradar.service.CommitGraphService.Kind;
import com.branchradar.service.CommitGraphService.Row;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CommitGraphServiceTest {

    private static GitLabClient.Commit commit(String id, String... parents) {
        return new GitLabClient.Commit(id, id, "title " + id, null, "kim", null, null, null, null, List.of(parents));
    }

    private static List<Row> layout(GitLabClient.Commit... commits) {
        return CommitGraphService.layout(List.of(commits), Map.of(), Map.of());
    }

    private static List<String> ids(List<Row> rows) {
        return rows.stream().map(r -> r.commit().id()).toList();
    }

    @Test
    void 한_줄_이력은_레인_하나() {
        List<Row> rows = layout(commit("c", "b"), commit("b", "a"), commit("a"));

        assertThat(rows).extracting(Row::lane).containsExactly(0, 0, 0);
        assertThat(rows.get(0).edges()).containsExactly(new Edge(0, 0, Kind.OUT));
        assertThat(rows.get(1).edges()).containsExactly(new Edge(0, 0, Kind.IN), new Edge(0, 0, Kind.OUT));
        assertThat(rows.get(2).edges()).containsExactly(new Edge(0, 0, Kind.IN));   // 루트: 아래로 선 없음
    }

    @Test
    void 분기와_병합() {
        // m(merge) ← d(develop 쪽), f(feature 쪽) ← 공통 조상 a
        List<Row> rows = layout(commit("m", "d", "f"), commit("f", "a"), commit("d", "a"), commit("a"));

        assertThat(ids(rows)).containsExactly("m", "f", "d", "a");
        Row m = rows.get(0);
        assertThat(m.merge()).isTrue();
        assertThat(m.edges()).containsExactly(new Edge(0, 0, Kind.OUT), new Edge(0, 1, Kind.OUT));
        Row f = rows.get(1);
        assertThat(f.lane()).isEqualTo(1);
        assertThat(f.edges()).containsExactly(new Edge(1, 1, Kind.IN), new Edge(0, 0, Kind.PASS), new Edge(1, 1, Kind.OUT));
        Row d = rows.get(2);
        // d 의 부모 a 는 이미 레인 1 이 기다리고 있으므로 그 레인으로 합친다
        assertThat(d.edges()).containsExactly(new Edge(0, 0, Kind.IN), new Edge(1, 1, Kind.PASS), new Edge(0, 1, Kind.OUT));
        Row a = rows.get(3);
        assertThat(a.lane()).isEqualTo(1);
        assertThat(a.edges()).containsExactly(new Edge(1, 1, Kind.IN));
    }

    @Test
    void 브랜치_머리가_둘이면_레인도_둘이고_공통_조상의_레인으로_합친다() {
        List<Row> rows = layout(commit("x", "a"), commit("y", "a"), commit("a", "old"));

        assertThat(rows).extracting(Row::lane).containsExactly(0, 1, 0);
        // y 의 부모 a 는 레인 0 이 이미 기다리고 있으므로 y 의 행에서 바로 레인 0 으로 꺾인다
        assertThat(rows.get(1).edges()).containsExactly(new Edge(0, 0, Kind.PASS), new Edge(1, 0, Kind.OUT));
        assertThat(rows.get(2).edges()).containsExactly(
                new Edge(0, 0, Kind.IN),
                new Edge(0, 0, Kind.OUT));                       // 읽은 범위 밖의 부모(old)로 선이 이어진다
    }

    @Test
    void 부모가_먼저_와도_자식_다음으로_옮긴다() {
        // 커밋 날짜가 뒤바뀌어 부모 a 가 자식 b 보다 먼저 온 경우
        List<Row> rows = layout(commit("a"), commit("c", "b"), commit("b", "a"));

        assertThat(ids(rows)).containsExactly("c", "b", "a");
        assertThat(rows).extracting(Row::lane).containsExactly(0, 0, 0);
    }

    @Test
    void 끝난_레인은_다음_브랜치가_다시_쓴다() {
        List<Row> rows = layout(commit("x", "a"), commit("y", "a"), commit("a"), commit("z", "w"));

        assertThat(rows.get(3).lane()).isZero();
    }

    @Test
    void 같은_커밋이_두_번_와도_한_번만_그린다() {
        List<Row> rows = layout(commit("b", "a"), commit("b", "a"), commit("a"));

        assertThat(ids(rows)).containsExactly("b", "a");
    }

    @Test
    void 라벨과_선_좌표() {
        List<Row> rows = CommitGraphService.layout(List.of(commit("b", "a")),
                Map.of("b", List.of("develop", "feature/x")), Map.of("b", List.of("v1.0.0")));

        assertThat(rows.get(0).branches()).containsExactly("develop", "feature/x");
        assertThat(rows.get(0).tags()).containsExactly("v1.0.0");
        assertThat(new Edge(0, 0, Kind.PASS).path()).isEqualTo("M10 0V40");
        assertThat(new Edge(0, 0, Kind.OUT).path()).isEqualTo("M10 20V40");
        assertThat(new Edge(0, 1, Kind.OUT).path()).isEqualTo("M10 20C10 33 24 27 24 40");
        assertThat(new Edge(1, 0, Kind.IN).path()).isEqualTo("M24 0C24 13 10 7 10 20");
        // 꺾이는 선은 커밋 쪽이 아닌 레인의 색
        assertThat(new Edge(0, 1, Kind.OUT).color()).isEqualTo(1);
        assertThat(new Edge(1, 0, Kind.IN).color()).isEqualTo(1);
    }
}
