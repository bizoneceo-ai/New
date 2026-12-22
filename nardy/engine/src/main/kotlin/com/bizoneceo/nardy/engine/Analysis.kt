package com.bizoneceo.nardy.engine

import kotlin.math.exp
import kotlin.math.max

/** One turn as it was played: the state when the dice landed and the moves made. */
class TurnRecord(val start: GameState, val moves: List<Move>)

enum class PlayStyle(val title: String) {
    ATTACKING("атакующий"),
    BALANCED("сбалансированный"),
    DEFENSIVE("защитный"),
}

enum class Severity(val title: String) {
    NOTICEABLE("заметная ошибка"),
    BAD("грубая ошибка"),
    VERY_BAD("очень грубая ошибка");

    companion object {
        fun of(cost: Float): Severity = when {
            cost >= 0.25f -> VERY_BAD
            cost >= 0.10f -> BAD
            else -> NOTICEABLE
        }
    }
}

class Mistake(
    val turn: Int,
    val dice: List<Int>,
    val player: Player,
    /** Position before the turn, to show the moves on the board. */
    val before: Position,
    val playedMoves: List<Move>,
    val bestMoves: List<Move>,
    /** Equity lost, in points per game. */
    val cost: Float,
) {
    val severity: Severity get() = Severity.of(cost)
    /** "провели шашку с 16 на 7" */
    val playedText: String get() = Analysis.describe(playedMoves, before.variant, player, past = true)
    /** "снять шашку с головы на 21" */
    val bestText: String get() = Analysis.describe(bestMoves, before.variant, player, past = false)
    /** A one-line hint about what the better move achieves, when one is obvious. */
    val why: String? get() = Analysis.why(before, playedMoves, bestMoves, player)
}

/** Short post-game review of one player. */
class GameReview(
    val player: Player,
    /** 0..100, 100 = always the computer's top choice. */
    val accuracy: Int,
    val decisions: Int,
    val errors: Int,
    val blunders: Int,
    val style: PlayStyle,
    val styleNote: String,
    val mistakes: List<Mistake>,
)

/**
 * Reviews a finished game with the same evaluator the computer plays with:
 * every non-forced turn is compared with the best move, which gives the
 * accuracy and the biggest mistakes; how much more (or less) risk the player
 * took than the best move gives the style.
 */
object Analysis {
    private const val ERROR = 0.04f
    private const val BLUNDER = 0.10f

    fun review(history: List<TurnRecord>, player: Player): GameReview {
        val variant = history.firstOrNull()?.start?.variant ?: Variant.LONG
        val net = Ai.netFor(variant)
        val ev = net?.let { NetEvaluator(it) }
        fun value(pos: Position, me: Player): Float =
            ev?.equity(pos, me) ?: (Ai.evaluate(pos, me) / 30.0).toFloat()

        var decisions = 0
        var scoreSum = 0.0
        var errors = 0
        var blunders = 0
        var styleSum = 0f
        val mistakes = ArrayList<Mistake>()
        var turnNo = 0

        for (rec in history) {
            val s = rec.start
            if (s.current != player) continue
            turnNo++
            val plans = Ai.allTurns(s.context)
            if (plans.size <= 1) continue
            var played = s.position
            for (m in rec.moves) played = played.apply(player, m)
            val playedValue = value(played, player)
            var best = plans[0]
            var bestValue = Float.NEGATIVE_INFINITY
            for (p in plans) {
                val v = value(p.result, player)
                if (v > bestValue) {
                    bestValue = v
                    best = p
                }
            }
            val loss = max(0f, bestValue - playedValue)
            decisions++
            scoreSum += exp(-loss / 0.07)
            if (loss >= ERROR) errors++
            if (loss >= BLUNDER) blunders++
            if (loss >= ERROR) {
                mistakes += Mistake(turnNo, s.dice, player, s.position, rec.moves, best.moves, loss)
            }
            styleSum += aggression(s.position, played, player, rec.moves) -
                aggression(s.position, best.result, player, best.moves)
        }

        val accuracy = if (decisions == 0) 100 else (100 * scoreSum / decisions).toInt()
        val lean = if (decisions == 0) 0f else styleSum / decisions
        val style = when {
            lean > 0.25f -> PlayStyle.ATTACKING
            lean < -0.25f -> PlayStyle.DEFENSIVE
            else -> PlayStyle.BALANCED
        }
        val note = when (variant) {
            Variant.SHORT -> when (style) {
                PlayStyle.ATTACKING -> "вы чаще компьютера били блоты и оставляли одиночные шашки под ударом"
                PlayStyle.DEFENSIVE -> "вы реже компьютера шли на риск: меньше боя и открытых шашек, чем было выгодно"
                PlayStyle.BALANCED -> "риск и бой примерно как у компьютера"
            }
            Variant.LONG -> when (style) {
                PlayStyle.ATTACKING -> "вы активнее компьютера строили заборы и занимали пункты на пути соперника"
                PlayStyle.DEFENSIVE -> "вы больше гнали шашки домой, чем перекрывали дорогу сопернику"
                PlayStyle.BALANCED -> "блокировка и продвижение примерно как у компьютера"
            }
        }
        return GameReview(
            player = player,
            accuracy = accuracy,
            decisions = decisions,
            errors = errors,
            blunders = blunders,
            style = style,
            styleNote = note,
            mistakes = mistakes.sortedByDescending { it.cost }.take(3).sortedBy { it.turn },
        )
    }

    /** Rough "how much pressure / risk" score of a turn. */
    private fun aggression(before: Position, after: Position, me: Player, moves: List<Move>): Float {
        val opp = me.opponent
        val v = after.variant
        return when (v) {
            Variant.SHORT -> {
                val hits = moves.count { it.hit }
                // Blots the opponent can actually reach.
                var exposed = 0
                for (r in 1..24) {
                    if (after.count(me, r) != 1) continue
                    var reachable = after.bar(opp) > 0 && r <= 6
                    for (q in 1 until r) if (r - q <= 6 && after.count(opp, 25 - q) > 0) reachable = true
                    if (reachable) exposed++
                }
                hits * 1.0f + exposed * 0.5f
            }
            Variant.LONG -> {
                // Points held on the opponent's path in front of their checkers.
                fun blockScore(p: Position): Float {
                    var score = 0f
                    var run = 0
                    for (q in 1..24) {
                        val mine = p.count(me, v.rel(me, v.abs(opp, q))) > 0
                        run = if (mine) run + 1 else 0
                        if (mine && (q + 1..24).any { p.count(opp, it) > 0 }) score += 0.3f + run * 0.15f
                    }
                    return score
                }
                blockScore(after) - blockScore(before)
            }
        }
    }

    /** "24/18 13/9*" with the point numbers printed on the board frame. */
    fun notation(moves: List<Move>, variant: Variant, player: Player): String =
        if (moves.isEmpty()) "нет хода"
        else moves.joinToString(" ") { m ->
            val from = if (m.from == BAR) "бар" else variant.abs(player, m.from).toString()
            val to = if (m.to == OFF) "выброс" else variant.abs(player, m.to).toString()
            "$from/$to" + if (m.hit) "*" else ""
        }

    // ------------------------------------------------------------ in words

    private class Chain(val start: Int, var end: Int, val hits: MutableList<Int> = ArrayList())

    /** Joins moves of the same checker: 16/13 13/7 is one checker from 16 to 7. */
    private fun chains(moves: List<Move>): List<Chain> {
        val result = ArrayList<Chain>()
        for (m in moves) {
            val c = result.lastOrNull { it.end == m.from && it.end != OFF }
                ?: Chain(m.from, m.from).also { result += it }
            c.end = m.to
            if (m.hit) c.hits += m.to
        }
        return result
    }

    private val COUNT_WORDS = mapOf(2 to "две", 3 to "три", 4 to "четыре")

    /**
     * "провели шашку с 16 на 7, сняли шашку с головы на 21" — points by the
     * numbers on the board frame.
     */
    fun describe(moves: List<Move>, variant: Variant, player: Player, past: Boolean): String {
        if (moves.isEmpty()) return if (past) "ходов не было" else "не ходить"
        fun abs(rel: Int) = variant.abs(player, rel)
        fun verb(pastForm: String, infinitive: String) = if (past) pastForm else infinitive
        val parts = LinkedHashMap<String, Int>()
        // Farthest checkers first (the head, then down the board), as a player would read it.
        for (c in chains(moves).sortedByDescending { it.start }) {
            val text = when {
                c.start == BAR -> verb("ввели", "ввести") + " {} с бара на ${abs(c.end)}"
                c.end == OFF -> verb("выбросили", "выбросить") + " {} с ${abs(c.start)}"
                variant == Variant.LONG && c.start == 24 -> verb("сняли", "снять") + " {} с головы на ${abs(c.end)}"
                else -> verb("провели", "провести") + " {} с ${abs(c.start)} на ${abs(c.end)}"
            } + c.hits.joinToString("") { " и " + verb("побили", "побить") + " шашку соперника на ${abs(it)}" }
            parts[text] = (parts[text] ?: 0) + 1
        }
        return parts.entries.joinToString(", ") { (text, n) ->
            text.replace("{}", if (n == 1) "шашку" else "${COUNT_WORDS[n] ?: n} шашки")
        }
    }

    /** Why the better move is better, when a simple reason stands out. */
    fun why(before: Position, played: List<Move>, best: List<Move>, me: Player): String? {
        val v = before.variant
        val opp = me.opponent
        var a = before
        for (m in played) a = a.apply(me, m)
        var b = before
        for (m in best) b = b.apply(me, m)
        fun abs(rel: Int) = v.abs(me, rel)

        if (b.off(me) > a.off(me)) return "в конце партии важнее выбрасывать шашки, чем двигать их по дому"
        when (v) {
            Variant.SHORT -> {
                val hitsA = played.count { it.hit }
                val hitsB = best.count { it.hit }
                if (hitsB > hitsA) return "бой отправлял шашку соперника на бар и отнимал у него темп"
                if (hitsA > hitsB) return "бой здесь мало давал, а ваши шашки оставались под ответным ударом"
                val newPoint = (1..12).firstOrNull { b.count(me, it) >= 2 && a.count(me, it) < 2 }
                if (newPoint != null) return "лучший ход закрывает пункт ${abs(newPoint)} — его не пройти сопернику"
                val blotsA = (1..24).count { a.count(me, it) == 1 }
                val blotsB = (1..24).count { b.count(me, it) == 1 }
                if (blotsA > blotsB) return "вы оставили больше одиночных шашек, которые соперник может побить"
                val backA = (19..24).sumOf { a.count(me, it) }
                val backB = (19..24).sumOf { b.count(me, it) }
                if (backB < backA) return "лучше было уводить задние шашки из дома соперника, пока путь открыт"
            }
            Variant.LONG -> {
                val headA = a.count(me, 24)
                val headB = b.count(me, 24)
                if (headB < headA) return "голову лучше разбирать каждый ход — иначе шашки застрянут"
                fun blockLen(p: Position): Int {
                    var run = 0
                    var best0 = 0
                    for (q in 1..24) {
                        val mine = p.count(me, v.rel(me, v.abs(opp, q))) > 0
                        run = if (mine) run + 1 else 0
                        if (mine && (q + 1..24).any { p.count(opp, it) > 0 }) best0 = maxOf(best0, run)
                    }
                    return best0
                }
                if (blockLen(b) > blockLen(a)) return "лучший ход строит забор на пути соперника"
                val newPoint = (1..23).firstOrNull { b.count(me, it) > 0 && a.count(me, it) == 0 }
                val pointsA = (1..23).count { a.count(me, it) > 0 }
                val pointsB = (1..23).count { b.count(me, it) > 0 }
                if (pointsB > pointsA && newPoint != null) {
                    return "лучший ход занимает пункт ${abs(newPoint)}: больше занятых пунктов — больше вариантов и меньше места сопернику"
                }
                val stackA = (1..23).maxOf { a.count(me, it) }
                val stackB = (1..23).maxOf { b.count(me, it) }
                if (stackA > stackB && stackA >= 5) return "много шашек на одном пункте — потеря гибкости"
            }
        }
        return null
    }
}
