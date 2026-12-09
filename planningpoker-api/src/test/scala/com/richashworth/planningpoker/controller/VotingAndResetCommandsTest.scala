package com.richashworth.planningpoker.controller

import com.richashworth.planningpoker.model.{CreateSessionRequest, Estimate}
import com.richashworth.planningpoker.service.SessionManager
import com.richashworth.planningpoker.util.MessagingUtils
import java.util.Locale.ROOT
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.scalacheck.Prop.propBoolean
import org.scalacheck.commands.Commands
import org.scalacheck.util.Pretty
import org.scalacheck.{Gen, Prop, Test as ScalaCheck}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

/** Runs the ScalaCheck property under JUnit. */
class VotingAndResetCommandsTest {

  @Test
  def controllersFollowTheSpec(): Unit = {
    val params = ScalaCheck.Parameters.default.withMinSuccessfulTests(500)
    val result = ScalaCheck.check(params, VotingAndReset.property())
    assertTrue(result.passed, Pretty.pretty(result, Pretty.Params(2)))
  }

  @Test
  def votingHasNoDoubleVotesUnderConcurrency(): Unit = {
    val params = ScalaCheck.Parameters.default.withMinSuccessfulTests(1000)
    val result = ScalaCheck.check(params, ConcurrentVoting.property(threadCount = 2))
    assertTrue(result.passed, Pretty.pretty(result, Pretty.Params(2)))
  }
}

/** The double-vote race from `specs/PlanningPoker.tla`: two concurrent votes by the same member must
  * never both be recorded (the spec's `NoDoubleVote`).
  *
  * ScalaCheck runs a sequential prefix of commands, then two sequences in parallel on separate
  * threads, and checks that the results fit some sequential order. A snapshot taken after a
  * concurrent call can include the other thread's work, so these postconditions check only the
  * invariant, which must hold in every state, rather than the exact state.
  */
object ConcurrentVoting extends Commands {
  import VotingAndReset.{Backend, Snapshot, Values, anyCase, key}

  val Voters = List("Alice", "Bob") // few voters, so the same member often votes on both threads

  case class Vote(m: String, v: String) extends SuccessCommand {
    type Result = Snapshot
    def preCondition(voted: Set[String]) = true
    def run(b: Backend) = { b.vote(m, v); b.snapshot }
    def nextState(voted: Set[String]) = voted + key(m)
    def postCondition(voted: Set[String], after: Snapshot): Prop =
      (after.ballots == after.model.votes.size) :|
        s"NoDoubleVote: ${after.ballots} ballots from ${after.model.votes.size} members"
  }

  def genCommand(voted: Set[String]): Gen[Command] =
    for { m <- Gen.oneOf(Voters).flatMap(anyCase); v <- Gen.oneOf(Values) } yield Vote(m, v)

  type State = Set[String] // members who have voted
  type Sut = Backend

  def genInitialState: Gen[Set[String]] = Gen.const(Set.empty)
  def initialPreCondition(voted: Set[String]): Boolean = voted.isEmpty
  def newSut(voted: Set[String]): Backend = new Backend
  def destroySut(b: Backend): Unit = ()
  def canCreateNewSut(
      s: Set[String],
      init: Iterable[Set[String]],
      running: Iterable[Backend]
  ): Boolean = true
}

/** Stateful property-based tests for the voting & reset slice, derived from the verified
  * `specs/VotingAndReset.tla`.
  *
  * Each TLA+ action is one ScalaCheck command: the action's guard becomes `preCondition` and its
  * primed variables become `nextState`, a pure function on the spec's state. ScalaCheck generates
  * random sequences of commands, runs them against the real controllers, and after each one checks
  * that the backend matches `nextState` and that the spec's invariants hold. On failure it shrinks
  * the sequence to a minimal one.
  */
object VotingAndReset extends Commands {

  val Host = "Alice"
  val Voters = List(Host, "Bob", "Carol")
  val Spectator = "Sam"
  val NonMember = "Eve"
  val Values = List("1", "2", "3", "5", "?")
  val IllegalValues = List("4", "42", "", "XL")
  val Legal = Set("1", "2", "3", "5", "8", "13", "?") // fibonacci, with "unsure"

  def key(user: String): String = user.toLowerCase(ROOT)

  /** The spec's variables: serverRound, serverVotes and history. */
  case class Model(
      round: Int = 0,
      votes: Map[String, String] = Map.empty,
      history: Vector[(Int, Map[String, String])] = Vector.empty
  )

  /** The backend's state read back as a Model, plus the raw ballot count, which a Map would hide. */
  case class Snapshot(model: Model, ballots: Int)

  /** The real SessionManager and controllers, with a session: host, two voters and a spectator. */
  class Backend {
    private val sessionManager = new SessionManager
    private val messaging = mock(classOf[MessagingUtils])
    private val game = new GameController(sessionManager, messaging)
    private val voting = new VoteController(sessionManager, messaging)
    private val sessionId =
      game.createSession(new CreateSessionRequest(Host, "fibonacci", null, true, null)).sessionId()
    Voters.tail.foreach(game.joinSession(sessionId, _, false))
    game.joinSession(sessionId, Spectator, true)

    def vote(m: String, v: String): Unit = voting.vote(sessionId, m, v)
    def reset(m: String): Unit = game.reset(sessionId, m, null)

    def snapshot: Snapshot = {
      val results = sessionManager.getResults(sessionId).asScala.toList
      val history = sessionManager.getCompletedRounds(sessionId).asScala.toVector
      Snapshot(
        Model(
          sessionManager.getRound(sessionId),
          byUser(results),
          history.map(r => r.round() -> byUser(r.votes().asScala.toList))
        ),
        results.size
      )
    }
  }

  def byUser(estimates: List[Estimate]): Map[String, String] =
    estimates.map(e => key(e.userName()) -> e.estimateValue()).toMap

  // ---------- spec actions ----------

  case class CastVote(m: String, v: String) extends Step {
    def preCondition(s: Model) = !s.votes.contains(key(m))
    def run(b: Backend) = { b.vote(m, v); b.snapshot }
    def nextState(s: Model) = s.copy(votes = s.votes + (key(m) -> v))
  }

  case class UpdateVote(m: String, v: String) extends Step {
    def preCondition(s: Model) = s.votes.get(key(m)).exists(_ != v)
    def run(b: Backend) = { b.vote(m, v); b.snapshot }
    def nextState(s: Model) = s.copy(votes = s.votes + (key(m) -> v))
  }

  case object ResetWithVotes extends Step {
    def preCondition(s: Model) = s.votes.nonEmpty
    def run(b: Backend) = { b.reset(Host); b.snapshot }
    def nextState(s: Model) = s.copy(
      history = s.history :+ (s.round -> s.votes),
      votes = Map.empty,
      round = s.round + 1
    )
  }

  case object ResetEmpty extends Step {
    def preCondition(s: Model) = s.votes.isEmpty
    def run(b: Backend) = { b.reset(Host); b.snapshot }
    def nextState(s: Model) = s.copy(round = s.round + 1)
  }

  /** Shared by every accepted action. After the backend runs the action, three things are checked:
    *
    *   1. The state matches the spec. The backend's round, votes and history must equal what the
    *      action's `nextState` says they should be. This is the check that catches a vote the
    *      backend dropped, because the state is still legal, just not what the spec says.
    *   2. `RoundMonotonic`: the round number is never lower than before the action (the spec's
    *      `[][serverRound' >= serverRound]_vars`). It compares two states, so it can't be an
    *      invariant.
    *   3. The invariants hold in the new state (see `invariants`).
    *
    * `VotesClearedAfterReset` is covered by (1): `nextState` for the reset actions empties the
    * votes, and the backend must match it.
    */
  trait Step extends SuccessCommand {
    type Result = Snapshot
    def postCondition(before: Model, after: Snapshot): Prop = {
      val expected = nextState(before)
      (after.model == expected) :| s"after $this expected $expected but was ${after.model}" &&
      (after.model.round >= before.round) :| "RoundMonotonic" &&
      invariants(after)
    }
  }

  /** Predicates over a single state, checked after every accepted action. Each is named after its
    * counterpart in `specs/VotingAndReset.tla`, except `OneVotePerMember`.
    *
    * Not checked here: `HistoryVotesLegal`, `KnownRoundBoundedByServer` and `ViewValuesLegal`.
    * The last two are about client views and in-flight broadcasts, which the backend doesn't hold.
    * The liveness property `ResetEventuallyObserved` can't be checked by a test.
    */
  def invariants(s: Snapshot): Prop =
    // No TLA+ counterpart: the spec's votes are a function from member to value, so a double vote
    // can't be written down. The backend keeps a list, so count the ballots against the members.
    (s.ballots == s.model.votes.size) :| "OneVotePerMember" &&
      // Every current vote is one of the session's legal values.
      s.model.votes.values.forall(Legal.contains) :| "AllVotesLegal" &&
      // Every completed round in the history is older than the current round.
      s.model.history.forall(_._1 < s.model.round) :| "HistoryRoundsBelowCurrent" &&
      // No completed round was saved with zero votes.
      s.model.history.forall(_._2.nonEmpty) :| "NoEmptySnapshots"

  // ---------- requests the spec's guards forbid: must throw and change nothing ----------

  case class RejectedVote(m: String, v: String) extends Rejected {
    def call(b: Backend) = b.vote(m, v)
    def expected = classOf[IllegalArgumentException]
  }

  case class NonHostReset(m: String) extends Rejected {
    def call(b: Backend) = b.reset(m)
    def expected =
      if key(m) == key(NonMember) then classOf[IllegalArgumentException]
      else classOf[HostActionException]
  }

  /** A request the spec's guards forbid. Two things are checked: the backend rejected it with the
    * expected exception, and the state is exactly what it was before. The host-only reset rule is
    * only visible this way, as a rejected `NonHostReset`.
    */
  trait Rejected extends Command {
    type Result = (Try[Unit], Snapshot)
    def call(b: Backend): Unit
    def expected: Class[? <: RuntimeException]
    def preCondition(s: Model) = true
    def nextState(s: Model) = s
    def run(b: Backend) = (Try(call(b)), b.snapshot)
    def postCondition(before: Model, result: Try[Result]): Prop = result match {
      case Success((outcome, after)) =>
        outcome.failed.toOption.exists(expected.isInstance(_)) :|
          s"$this should be rejected with ${expected.getSimpleName} but got $outcome" &&
        (after.model == before) :| s"$this should change nothing"
      case Failure(e) => Prop.falsified :| s"could not read the backend: $e"
    }
  }

  // ---------- generators: the spec's Next ----------

  def anyCase(name: String): Gen[String] =
    Gen.oneOf(name, name.toLowerCase(ROOT), name.toUpperCase(ROOT))

  val voter: Gen[String] = Gen.oneOf(Voters).flatMap(anyCase)
  val value: Gen[String] = Gen.oneOf(Values)

  def genCommand(s: Model): Gen[Command] = Gen.frequency(
    6 -> voter.flatMap(m =>
      s.votes.get(key(m)) match {
        case None          => value.map(CastVote(m, _))
        case Some(current) => Gen.oneOf(Values.filterNot(_ == current)).map(UpdateVote(m, _))
      }
    ),
    3 -> Gen.const(if s.votes.isEmpty then ResetEmpty else ResetWithVotes),
    1 -> (for { m <- Gen.oneOf(Voters); v <- Gen.oneOf(IllegalValues) } yield RejectedVote(m, v)),
    1 -> (for { m <- Gen.oneOf(Spectator, NonMember).flatMap(anyCase); v <- value } yield
      RejectedVote(m, v)),
    1 -> Gen.oneOf("Bob", Spectator, NonMember).flatMap(anyCase).map(NonHostReset(_))
  )

  // ---------- Commands plumbing ----------

  type State = Model
  type Sut = Backend

  def genInitialState: Gen[Model] = Gen.const(Model())
  def initialPreCondition(s: Model): Boolean = s == Model()
  def newSut(s: Model): Backend = new Backend
  def destroySut(b: Backend): Unit = ()
  def canCreateNewSut(s: Model, init: Iterable[Model], running: Iterable[Backend]): Boolean = true
}
