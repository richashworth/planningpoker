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
import net.jqwik.api.state.Action;
import net.jqwik.api.state.ActionChain;
import net.jqwik.api.state.Transformer;

/**
 * Stateful property-based tests for the voting & reset slice, written with jqwik's {@link
 * ActionChain} API so that each TLA+ action in {@code specs/VotingAndReset.tla} maps to one jqwik
 * {@link Action}: the action's guard becomes {@code precondition}, and its primed variables become
 * the update to the model inside the transformer.
 *
 * <p>The chain's state is a {@link World}: the real controllers plus the spec's variables ({@code
 * serverRound}, {@code serverVotes}, {@code history}). Each action calls the backend, applies the
 * spec's update to the model, and checks the two agree. The spec's invariants are registered on the
 * chain and checked after every step. On failure, jqwik shrinks the chain to a minimal sequence.
 *
 * <p>Sequences run on a single thread: see {@link VotingAndResetConcurrencyTest} for interleavings.
 */
class VotingAndResetPropertyTest {

  private static final String HOST = "Alice";
  private static final List<String> VOTERS = List.of(HOST, "Bob", "Carol");
  private static final String SPECTATOR = "Sam";
  private static final String NON_MEMBER = "Eve";
  private static final List<String> VALUES = List.of("1", "2", "3", "5", "?");
  private static final List<String> ILLEGAL_VALUES = List.of("4", "42", "", "XL");

  @Property(tries = 500)
  void controllersFollowTheSpec(@ForAll("chains") ActionChain<World> chain) {
    chain
        .withInvariant("OneVotePerMember", World::checkOneVotePerMember)
        .withInvariant("AllVotesLegal", World::checkAllVotesLegal)
        .withInvariant("HistoryRoundsBelowCurrent", World::checkHistoryRoundsBelowCurrent)
        .withInvariant("NoEmptySnapshots", World::checkNoEmptySnapshots)
        .run();
  }

  @Provide
  Arbitrary<ActionChain<World>> chains() {
    return ActionChain.startWith(World::new)
        .withAction(3, new CastVote())
        .withAction(3, new UpdateVote())
        .withAction(2, resetWithVotes())
        .withAction(1, resetEmpty())
        .withAction(1, new RejectedVote())
        .withAction(1, new NonHostReset())
        .withMaxTransformations(30);
  }

  // ---------- spec actions ----------

  /** CastVote(m, v): guard serverVotes[m] = NoVote. */
  static class CastVote implements Action.Dependent<World> {
    @Override
    public boolean precondition(World w) {
      return VOTERS.stream().anyMatch(m -> !w.hasVoted(m));
    }

    @Override
    public Arbitrary<Transformer<World>> transformer(World w) {
      Arbitrary<String> notYetVoted =
          anyCase(Arbitraries.of(VOTERS.stream().filter(m -> !w.hasVoted(m)).toList()));
      return Combinators.combine(notYetVoted, Arbitraries.of(VALUES))
          .as(
              (m, v) ->
                  Transformer.mutate(
                      "CastVote(" + m + ", " + v + ")",
                      s -> {
                        s.voteController.vote(s.sessionId, m, v);
                        s.serverVotes.put(key(m), v);
                        s.checkMatchesSpec();
                      }));
    }
  }

  /** UpdateVote(m, v): guards serverVotes[m] \in LegalValues and serverVotes[m] # v. */
  static class UpdateVote implements Action.Dependent<World> {
    @Override
    public boolean precondition(World w) {
      return !w.serverVotes.isEmpty();
    }

    @Override
    public Arbitrary<Transformer<World>> transformer(World w) {
      Arbitrary<String> hasVoted =
          anyCase(Arbitraries.of(VOTERS.stream().filter(w::hasVoted).toList()));
      return hasVoted.flatMap(
          m ->
              Arbitraries.of(VALUES)
                  .filter(v -> !v.equals(w.serverVotes.get(key(m))))
                  .map(
                      v ->
                          Transformer.mutate(
                              "UpdateVote(" + m + ", " + v + ")",
                              s -> {
                                s.voteController.vote(s.sessionId, m, v);
                                s.serverVotes.put(key(m), v);
                                s.checkMatchesSpec();
                              })));
    }
  }

  /** ResetWithVotes: guard HasAnyVote(serverVotes); snapshot, clear, increment. */
  static Action<World> resetWithVotes() {
    return Action.<World>when(w -> !w.serverVotes.isEmpty())
        .describeAs("ResetWithVotes")
        .justMutate(
            w -> {
              w.gameController.reset(w.sessionId, HOST, null);
              w.history.add(Map.copyOf(w.serverVotes));
              w.serverVotes.clear();
              w.serverRound++;
              w.checkMatchesSpec();
            });
  }

  /** ResetEmpty: guard ~HasAnyVote(serverVotes); increment only. */
  static Action<World> resetEmpty() {
    return Action.<World>when(w -> w.serverVotes.isEmpty())
        .describeAs("ResetEmpty")
        .justMutate(
            w -> {
              w.gameController.reset(w.sessionId, HOST, null);
              w.serverRound++;
              w.checkMatchesSpec();
            });
  }

  // ---------- requests the spec's guards forbid: must throw and change nothing ----------

  static class RejectedVote implements Action.Independent<World> {
    @Override
    public Arbitrary<Transformer<World>> transformer() {
      Arbitrary<String[]> illegalValue =
          Combinators.combine(Arbitraries.of(VOTERS), Arbitraries.of(ILLEGAL_VALUES))
              .as((m, v) -> new String[] {m, v});
      Arbitrary<String[]> notAVoter =
          Combinators.combine(
                  anyCase(Arbitraries.of(SPECTATOR, NON_MEMBER)), Arbitraries.of(VALUES))
              .as((m, v) -> new String[] {m, v});
      return Arbitraries.oneOf(illegalValue, notAVoter)
          .map(
              mv ->
                  Transformer.mutate(
                      "RejectedVote(" + mv[0] + ", " + mv[1] + ")",
                      s -> {
                        assertThrows(
                            IllegalArgumentException.class,
                            () -> s.voteController.vote(s.sessionId, mv[0], mv[1]));
                        s.checkMatchesSpec();
                      }));
    }
  }

  static class NonHostReset implements Action.Independent<World> {
    @Override
    public Arbitrary<Transformer<World>> transformer() {
      return anyCase(Arbitraries.of("Bob", SPECTATOR, NON_MEMBER))
          .map(
              m ->
                  Transformer.mutate(
                      "NonHostReset(" + m + ")",
                      s -> {
                        assertThrows(
                            expectedRejection(m),
                            () -> s.gameController.reset(s.sessionId, m, null),
                            "only the host may reset, but " + m + " succeeded");
                        s.checkMatchesSpec();
                      }));
    }
  }

  /** Non-members fail the membership check; other members fail requireHost. */
  private static Class<? extends RuntimeException> expectedRejection(String user) {
    return NON_MEMBER.equalsIgnoreCase(user)
        ? IllegalArgumentException.class
        : HostActionException.class;
  }

  // ---------- the chain's state: real backend + the spec's variables ----------

  static final class World {
    final SessionManager sessionManager = new SessionManager();
    final MessagingUtils messagingUtils = mock(MessagingUtils.class);
    final GameController gameController = new GameController(sessionManager, messagingUtils);
    final VoteController voteController = new VoteController(sessionManager, messagingUtils);
    final String sessionId;
    final Set<String> legalValues;

    // The spec's variables
    int serverRound = 0;
    final Map<String, String> serverVotes = new HashMap<>(); // keyed by lower-cased name
    final List<Map<String, String>> history = new ArrayList<>();

    World() {
      sessionId =
          gameController
              .createSession(new CreateSessionRequest(HOST, "fibonacci", null, true, null))
              .sessionId();
      for (String voter : VOTERS.subList(1, VOTERS.size())) {
        gameController.joinSession(sessionId, voter, false);
      }
      gameController.joinSession(sessionId, SPECTATOR, true);
      legalValues = new HashSet<>(sessionManager.getSessionLegalValues(sessionId));
    }

    boolean hasVoted(String member) {
      return serverVotes.containsKey(key(member));
    }

    void checkMatchesSpec() {
      assertEquals(serverRound, sessionManager.getRound(sessionId), "serverRound");
      assertEquals(serverVotes, byUser(sessionManager.getResults(sessionId)), "serverVotes");
      assertEquals(
          history,
          sessionManager.getCompletedRounds(sessionId).stream()
              .map(r -> byUser(r.votes()))
              .toList(),
          "history");
    }

    void checkOneVotePerMember() {
      Set<String> seen = new HashSet<>();
      for (Estimate e : sessionManager.getResults(sessionId)) {
        assertTrue(seen.add(key(e.userName())), "more than one vote for " + e.userName());
      }
    }

    void checkAllVotesLegal() {
      for (Estimate e : sessionManager.getResults(sessionId)) {
        assertTrue(legalValues.contains(e.estimateValue()), e.toString());
      }
    }

    void checkHistoryRoundsBelowCurrent() {
      int round = sessionManager.getRound(sessionId);
      for (Round r : sessionManager.getCompletedRounds(sessionId)) {
        assertTrue(r.round() < round, r.round() + " >= " + round);
      }
    }

    void checkNoEmptySnapshots() {
      for (Round r : sessionManager.getCompletedRounds(sessionId)) {
        assertTrue(!r.votes().isEmpty(), "empty snapshot for round " + r.round());
      }
    }

    @Override
    public String toString() {
      return "World[round=" + serverRound + ", votes=" + serverVotes + "]";
    }
  }

  // ---------- helpers ----------

  private static String key(String user) {
    return user.toLowerCase(Locale.ROOT);
  }

  private static Map<String, String> byUser(List<Estimate> estimates) {
    Map<String, String> map = new HashMap<>();
    for (Estimate e : estimates) {
      map.put(key(e.userName()), e.estimateValue());
    }
    return map;
  }

  /** Membership, host and replacement checks are case-insensitive, so vary the case. */
  private static Arbitrary<String> anyCase(Arbitrary<String> names) {
    return Combinators.combine(names, Arbitraries.of(0, 1, 2))
        .as(
            (name, c) ->
                switch (c) {
                  case 1 -> name.toLowerCase(Locale.ROOT);
                  case 2 -> name.toUpperCase(Locale.ROOT);
                  default -> name;
                });
  }
}
