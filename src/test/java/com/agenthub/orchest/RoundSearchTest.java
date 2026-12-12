package com.agenthub.orchest;

import com.agenthub.core.Models.Message;
import java.util.ArrayList;
import java.util.List;

/** Plain-Java regression harness: no test framework or new runtime dependency. */
public final class RoundSearchTest {
    private static int checks;

    public static void main(String[] args) {
        List<Message> msgs = new ArrayList<>();
        msgs.add(msg(1, "user", "first request\nsecond line NEEDLE"));
        msgs.add(msg(2, "assistant", "needle only in answer"));
        msgs.add(msg(3, "user", "unrelated question"));
        msgs.add(msg(4, "assistant", "answer two"));
        msgs.add(msg(5, "user", "Literal [a].* and .* please"));
        msgs.add(msg(6, "assistant", "answer three"));

        SessionService.RoundSearchResult r = SessionService.searchRounds(msgs, "needle");
        eq(3, r.totalRounds(), "total rounds");
        eq(1, r.totalMatches(), "only user instruction matches");
        eq(1, r.rounds().size(), "one returned round");
        eq(1, r.rounds().get(0).roundNo(), "original absolute round number");
        eq(2, r.rounds().get(0).items().size(), "whole round includes all assistant messages");

        r = SessionService.searchRounds(msgs, "needle");
        eq(1, r.totalMatches(), "case insensitive");
        r = SessionService.searchRounds(msgs, "answer two");
        eq(0, r.totalMatches(), "assistant text excluded");
        r = SessionService.searchRounds(msgs, "second line");
        eq(1, r.totalMatches(), "full multiline content");
        r = SessionService.searchRounds(msgs, "[a].*");
        eq(1, r.totalMatches(), "literal metacharacters");
        r = SessionService.searchRounds(msgs, "[a].+");
        eq(0, r.totalMatches(), "not a regular expression");
        r = SessionService.searchRounds(msgs, "nothing");
        eq(3, r.totalRounds(), "total stays known on no matches");
        eq(0, r.totalMatches(), "no matches");
        eq(0, r.rounds().size(), "no result rows");

        // 空格分隔的多个关键字：要全部出现在同一条我的指令里才算命中（指令很长时靠多词收窄）。
        r = SessionService.searchRounds(msgs, "first NEEDLE");
        eq(1, r.totalMatches(), "all space-separated keywords must match");
        r = SessionService.searchRounds(msgs, "needle   first");
        eq(1, r.totalMatches(), "keyword order and extra spaces do not matter");
        r = SessionService.searchRounds(msgs, "needle\u3000first");
        eq(1, r.totalMatches(), "full-width space also separates keywords");
        r = SessionService.searchRounds(msgs, "needle unrelated");
        eq(0, r.totalMatches(), "one missing keyword rejects the round");
        r = SessionService.searchRounds(msgs, "needle second");
        eq(1, r.totalMatches(), "keywords can come from different lines of the same instruction");
        r = SessionService.searchRounds(msgs, "   ");
        eq(0, r.totalMatches(), "blank-only query is safe");

        List<Message> many = new ArrayList<>();
        for (int i = 1; i <= 105; i++) many.add(msg(i, "user", "match " + i));
        r = SessionService.searchRounds(many, "match");
        eq(105, r.totalRounds(), "large total rounds");
        eq(105, r.totalMatches(), "real total beyond response cap");
        eq(true, r.truncated(), "truncated flag");
        eq(100, r.rounds().size(), "at most 100 returned rounds");
        eq(1, r.rounds().get(0).roundNo(), "first absolute round");
        eq(100, r.rounds().get(99).roundNo(), "last returned absolute round");

        eq(0, SessionService.searchRounds(msgs, "").totalMatches(), "blank query is safe");
        eq(0, SessionService.searchRounds(msgs, null).totalMatches(), "null query is safe");
        List<Message> image = List.of(msg(7, "user", "recognize this photo\n〔这条指令附带 1 张图；图只随这一条发一次，往后的历史里不再有它〕"));
        eq(0, SessionService.searchRounds(image, "张图").totalMatches(), "platform attachment marker excluded");
        eq(1, SessionService.searchRounds(image, "photo").totalMatches(), "actual instruction still matches");
        String quoted = "〔引用第 1 轮 · 任务 t-old · 我的指令 + Agent 回答，共 10 字〕\n"
            + "OLDNEEDLE from a quoted answer\n〔引用结束〕\n\n【本次问题】\nCURRENT";
        List<Message> quote = List.of(msg(8, "user", quoted));
        eq(0, SessionService.searchRounds(quote, "OLDNEEDLE").totalMatches(),
            "quoted history block excluded");
        eq(1, SessionService.searchRounds(quote, "CURRENT").totalMatches(),
            "current question after quote still matches");
        System.out.println("RoundSearchTest: " + checks + " checks passed");
    }

    private static Message msg(long id, String role, String content) {
        return new Message(id, "s-test", role, null, content, id, true);
    }

    private static void eq(Object expected, Object actual, String label) {
        checks++;
        if (!expected.equals(actual)) throw new AssertionError(label + ": expected " + expected + ", got " + actual);
    }
}
