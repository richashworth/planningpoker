package com.richashworth.planningpoker.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.richashworth.planningpoker.model.CreateSessionRequest;
import com.richashworth.planningpoker.model.Estimate;
import com.richashworth.planningpoker.model.Round;
import com.richashworth.planningpoker.service.SessionManager;
import com.richashworth.planningpoker.util.MessagingUtils;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;

/**
 * Property-based tests for the voting & reset slice, derived from the verified {@code
 * specs/VotingAndReset.tla}.
 *
 * <p>jqwik generates random sequences of spec actions ({@code CastVote}, {@code UpdateVote}, {@code
 * ResetWithVotes}, {@code ResetEmpty}) plus requests the spec's guards should reject (illegal
 * values, non-members, spectators, non-host resets). Each step is applied both to the real
 * controllers and to a small reference model that mirrors the spec's variables ({@code
 * serverRound}, {@code serverVotes}, {@code history}). After every step the test checks that the
 * two agree and that the spec's safety invariants hold. On failure, jqwik shrinks the sequence to a
 * minimal reproduction.
 *
 * <p>Scope: sequences run on a single thread, so these tests check the logic of each action, not
 * thread interleavings. Interleavings are covered by TLC (exhaustively, on the model) and by {@link
 * VotingAndResetConcurrencyTest} (by stress, on the code).
 */
class VotingAndResetPropertyTest {

  private static final String HOST = "Alice";
  private static final List<String> VOTERS = List.of(HOST, "Bob", "Carol");
  private static final String SPECTATOR = "Sam";
  private static final String NON_MEMBER = "Eve";
  private static final List<String> ILLEGAL_VALUES = List.of("4", "42", "", "XL");

  /** A single request against the backend. */
  sealed interface Op permits Vote, Reset {}

  record Vote(String user, String value) implements Op {}

  record Reset(String user) implements Op {}

  @Property(tries = 500)
  void controllersFollowTheSpec(@ForAll("operations") List<Op> ops) {
    SessionManager sessionManager = new SessionManager();
    MessagingUtils messagingUtils = mock(MessagingUtils.class);
    GameController gameController = new GameController(sessionManager, messagingUtils);
    VoteController voteController = new VoteController(sessionManager, messagingUtils);

    String sessionId =
        gameController
            .createSession(new CreateSessionRequest(HOST, "fibonacci", null, true, null))
            .sessionId();
    for (String voter : VOTERS.subList(1, VOTERS.size())) {
      gameController.joinSession(sessionId, voter, false);
    }
    gameController.joinSession(sessionId, SPECTATOR, true);

    Set<String> legalValues = new HashSet<>(sessionManager.getSessionLegalValues(sessionId));
    Model model = new Model();

    for (Op op : ops) {
      int roundBefore = sessionManager.getRound(sessionId);
      switch (op) {
        case Vote v -> {
          if (model.canVote(v.user(), legalValues.contains(v.value()))) {
            voteController.vote(sessionId, v.user(), v.value());
            model.vote(v.user(), v.value());
          } else {
            assertThrows(
                IllegalArgumentException.class,
                () -> voteController.vote(sessionId, v.user(), v.value()),
                "spec guard should reject " + v);
          }
        }
        case Reset r -> {
          if (model.isHost(r.user())) {
            gameController.reset(sessionId, r.user(), null);
            model.reset();
          } else {
            // Non-members fail the membership check; members who aren't the host fail requireHost.
            Class<? extends RuntimeException> expected =
                model.isMember(r.user())
                    ? HostActionException.class
                    : IllegalArgumentException.class;
            assertThrows(
                expected,
                () -> gameController.reset(sessionId, r.user(), null),
                "only the host may reset, but " + r + " succeeded");
          }
        }
      }
      assertMatchesModel(model, sessionManager, sessionId, op);
      assertInvariants(sessionManager, sessionId, legalValues, roundBefore);
    }
  }

  // ---------- reference model: the spec's serverRound / serverVotes / history ----------

  private static final class Model {
    int round = 0;
    final Map<String, String> votes = new HashMap<>(); // keyed by lower-cased user name
    final List<Map<String, String>> history = new ArrayList<>();

    boolean canVote(String user, boolean legalValue) {
      return legalValue && isVoter(user);
    }

    boolean isVoter(String user) {
      return VOTERS.stream().anyMatch(v -> v.equalsIgnoreCase(user));
    }

    boolean isMember(String user) {
      return isVoter(user) || SPECTATOR.equalsIgnoreCase(user);
    }

    boolean isHost(String user) {
      return HOST.equalsIgnoreCase(user);
    }

    /** CastVote when the member has no vote yet; UpdateVote (replace) when they do. */
    void vote(String user, String value) {
      votes.put(user.toLowerCase(Locale.ROOT), value);
    }

    /** ResetWithVotes snapshots a non-empty round; ResetEmpty does not. Both clear and advance. */
    void reset() {
      if (!votes.isEmpty()) {
        history.add(Map.copyOf(votes));
      }
      votes.clear();
      round++;
    }
  }

  private static Map<String, String> byUser(List<Estimate> estimates) {
    Map<String, String> map = new HashMap<>();
    for (Estimate e : estimates) {
      map.put(e.userName().toLowerCase(Locale.ROOT), e.estimateValue());
    }
    return map;
  }

  private static void assertMatchesModel(
      Model model, SessionManager sessionManager, String sessionId, Op op) {
    assertEquals(model.round, sessionManager.getRound(sessionId), "round after " + op);
    assertEquals(model.votes, byUser(sessionManager.getResults(sessionId)), "votes after " + op);
    List<Map<String, String>> actualHistory =
        sessionManager.getCompletedRounds(sessionId).stream().map(r -> byUser(r.votes())).toList();
    assertEquals(model.history, actualHistory, "history after " + op);
  }

  // ---------- the spec's safety invariants, checked against the real state ----------

  private static void assertInvariants(
      SessionManager sessionManager, String sessionId, Set<String> legalValues, int roundBefore) {
    int round = sessionManager.getRound(sessionId);
    List<Estimate> votes = sessionManager.getResults(sessionId);
    List<Round> history = sessionManager.getCompletedRounds(sessionId);

    // RoundMonotonic
    assertTrue(round >= roundBefore, "RoundMonotonic: " + roundBefore + " -> " + round);

    // TypeOK: at most one vote per member per round (serverVotes is a function of Members)
    Set<String> voters = new HashSet<>();
    for (Estimate e : votes) {
      assertTrue(
          voters.add(e.userName().toLowerCase(Locale.ROOT)),
          "TypeOK: more than one vote for " + e.userName());
    }

    // AllVotesLegal
    for (Estimate e : votes) {
      assertTrue(legalValues.contains(e.estimateValue()), "AllVotesLegal: " + e);
    }

    for (Round r : history) {
      // HistoryRoundsBelowCurrent
      assertTrue(r.round() < round, "HistoryRoundsBelowCurrent: " + r.round() + " >= " + round);
      // NoEmptySnapshots
      assertTrue(!r.votes().isEmpty(), "NoEmptySnapshots: round " + r.round());
      // HistoryVotesLegal
      for (Estimate e : r.votes()) {
        assertTrue(legalValues.contains(e.estimateValue()), "HistoryVotesLegal: " + e);
      }
    }
  }

  // ---------- generators ----------

  @Provide
  Arbitrary<List<Op>> operations() {
    return Arbitraries.frequencyOf(
            Tuple.of(6, legalVote()), Tuple.of(2, rejectedVote()), Tuple.of(3, reset()))
        .list()
        .ofMaxSize(30);
  }

  /** User names with random casing: membership and host checks are case-insensitive. */
  private Arbitrary<String> withRandomCase(Arbitrary<String> names) {
    return Combinators.combine(names, Arbitraries.of(0, 1, 2))
        .as(
            (name, c) ->
                switch (c) {
                  case 1 -> name.toLowerCase(Locale.ROOT);
                  case 2 -> name.toUpperCase(Locale.ROOT);
                  default -> name;
                });
  }

  private Arbitrary<Op> legalVote() {
    return Combinators.combine(
            withRandomCase(Arbitraries.of(VOTERS)), Arbitraries.of("1", "2", "3", "5", "?"))
        .as(Vote::new);
  }

  private Arbitrary<Op> rejectedVote() {
    Arbitrary<Op> illegalValue =
        Combinators.combine(Arbitraries.of(VOTERS), Arbitraries.of(ILLEGAL_VALUES)).as(Vote::new);
    Arbitrary<Op> notAVoter =
        Combinators.combine(
                withRandomCase(Arbitraries.of(SPECTATOR, NON_MEMBER)), Arbitraries.of("1", "2"))
            .as(Vote::new);
    return Arbitraries.oneOf(illegalValue, notAVoter);
  }

  private Arbitrary<Op> reset() {
    return withRandomCase(Arbitraries.of(HOST, "Bob", SPECTATOR, NON_MEMBER)).map(Reset::new);
  }
}
