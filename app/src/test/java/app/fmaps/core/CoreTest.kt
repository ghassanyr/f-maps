package app.fmaps.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDate
import java.time.LocalDateTime

/** Builds a small timetable in the format of tools/model.py. */
private class Toy {
    private class P(val line: Int, val stops: List<Int>, val minutes: List<Int>, val starts: List<Pair<Int, Int>>, val code: String)

    private val strings = ArrayList<String>()
    private val patterns = ArrayList<P>()
    val stops = ArrayList<Point>()
    val stations = HashSet<Int>() // stops of the metro

    /** (stop, next stop) to the steps of the way between them, in 1/100,000 degree: north, east, north, east... */
    val shapes = LinkedHashMap<Pair<Int, Int>, List<Int>>()

    private fun text(s: String): Int {
        if (s !in strings) strings += s
        return strings.indexOf(s)
    }

    fun stop(metresEast: Int): Int {
        stops += Point(41.0, 29.0 + metresEast / 83_900.0)
        return stops.size - 1
    }

    /** [starts] are (minute after midnight, days). */
    fun line(stops: List<Int>, minutes: List<Int>, vararg starts: Pair<Int, Int>, code: String = "L${patterns.size}") {
        patterns += P(patterns.size, stops, minutes, starts.sortedBy { it.first }, code)
    }

    fun build(): Network {
        val out = ByteArrayOutputStream()
        fun put(size: Int, v: Int) =
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array(), 0, size)
        stops.indices.forEach { text("S$it") }
        patterns.indices.forEach { text("L$it"); text(patterns[it].code) }
        listOf(0x50414D46, 2, 20261219, strings.size).forEach { put(4, it) }
        strings.forEach { put(2, it.length); out.write(it.toByteArray()) }
        put(4, stops.size)
        stops.forEachIndexed { i, s ->
            repeat(3) { put(4, text("S$i")) }
            put(4, Math.round(s.lat * 1e6).toInt())
            put(4, Math.round(s.lon * 1e6).toInt())
            put(1, if (i in stations) Mode.METRO.ordinal else 0)
        }
        put(4, patterns.size)
        patterns.indices.forEach { i -> repeat(3) { put(4, text("L$i")) }; put(1, 0); put(1, 0); put(4, 0) }
        put(4, patterns.size)
        for (p in patterns) {
            put(2, p.line)
            put(4, text(p.code))
            put(4, text("L${p.line}"))
            put(2, p.stops.size)
            put(2, p.starts.size)
            p.stops.forEach { put(2, it) }
            p.minutes.forEach { put(2, Math.round(it * 65535.0 / p.minutes.last()).toInt()) }
            p.starts.forEach { put(2, it.first) }
            p.starts.forEach { _ -> put(2, p.minutes.last()) }
            p.starts.forEach { put(1, it.second) }
        }
        val walks = stops.indices.flatMap { a -> stops.indices.filter { it != a }.map { a to it } }
            .filter { (a, b) -> stops[a].metresTo(stops[b]) <= 400 }
        put(4, walks.size)
        (0..stops.size).forEach { i -> put(4, walks.count { it.first < i }) }
        walks.forEach { put(2, it.second) }
        walks.forEach { (a, b) -> put(2, Router.walkSeconds(stops[a].metresTo(stops[b]))) }
        put(4, shapes.size)
        for ((hop, steps) in shapes) {
            put(2, hop.first)
            put(2, hop.second)
            put(2, steps.size / 2)
            steps.forEach { put(2, it) }
        }
        return Network(out.toByteArray())
    }
}

private const val ALL = 127
private val SATURDAY: LocalDate = LocalDate.of(2026, 12, 19)
private fun at(h: Int, m: Int) = h * 3600 + m * 60

class ToyRouterTest {
    private val toy = Toy()
    private fun plan(a: Int, b: Int, time: Int, date: LocalDate = SATURDAY) =
        Router(toy.build()).plan(toy.stops[a], toy.stops[b], date, time)

    @Test fun directRideWithExactTimes() {
        val (a, b, c) = listOf(0, 5000, 10000).map(toy::stop)
        toy.line(listOf(a, b, c), listOf(0, 10, 25), 600 to ALL, 630 to ALL)
        val j = plan(a, c, at(10, 5)).single()
        assertEquals(at(10, 30), j.start)
        assertEquals(at(10, 55), j.end)
        assertEquals(at(10, 40), plan(a, b, at(10, 5)).single().end)
    }

    @Test fun changeWithAWalkLeavingAsLateAsPossible() {
        val (a, b, b2, c) = listOf(0, 8000, 8200, 16000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 600 to ALL, 610 to ALL, 620 to ALL)
        toy.line(listOf(b2, c), listOf(0, 10), 640 to ALL)
        val j = plan(a, c, at(10, 0)).single()
        assertEquals(listOf(at(10, 20), at(10, 40)), j.rides.map { it.start })
        assertEquals(at(10, 50), j.end)
        val walk = j.legs[1] as Walk
        assertEquals(b, walk.from)
        assertEquals(b2, walk.to)
    }

    @Test fun tooShortConnectionIsNotUsed() {
        val (a, b, c) = listOf(0, 8000, 16000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 600 to ALL)
        toy.line(listOf(b, c), listOf(0, 10), 610 to ALL, 640 to ALL)
        assertEquals(at(10, 50), plan(a, c, at(10, 0)).single().end)
    }

    @Test fun fasterWithAChangeAndSlowerWithoutAreBothOffered() {
        val (a, b, c) = listOf(0, 8000, 16000).map(toy::stop)
        toy.line(listOf(a, c), listOf(0, 60), 600 to ALL)
        toy.line(listOf(a, b), listOf(0, 10), 600 to ALL)
        toy.line(listOf(b, c), listOf(0, 30), 620 to ALL)
        assertEquals(listOf(1, 2), plan(a, c, at(10, 0)).map { it.rides.size })
    }

    @Test fun anotherLineBetweenTheSameStopsDoesNotHideARealAlternative() {
        val (a, a2, b) = listOf(0, 600, 8000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 600 to ALL)
        toy.line(listOf(a, b), listOf(0, 10), 601 to ALL)
        toy.line(listOf(a2, b), listOf(0, 10), 615 to ALL)
        val net = toy.build()
        val found = Router(net).plan(toy.stops[a], toy.stops[b], SATURDAY, at(10, 0))
        assertEquals(listOf(a, a2), found.map { net.patternStops[it.rides.single().board] })
    }

    @Test fun daysOfServiceMidnightAndHolidays() {
        val (a, b) = listOf(0, 8000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 1470 to 16, 540 to 64) // 24:30 on Fridays, 09:00 on Sundays
        assertEquals(at(0, 30), plan(a, b, at(0, 10)).single().start)
        assertEquals(at(33, 0), plan(a, b, at(23, 0)).single().start)
        // 1 January 2027 is a Friday, but a holiday.
        assertEquals(at(9, 0), plan(a, b, at(1, 0), LocalDate.of(2027, 1, 1)).single().start)
    }

    @Test fun aRideIsDrawnAlongItsTrackAndStraightWhereThereIsNone() {
        val (a, b, c) = listOf(0, 5000, 10000).map(toy::stop)
        toy.line(listOf(a, b, c), listOf(0, 10, 25), 600 to ALL)
        toy.shapes[a to b] = listOf(100, 1000, 0, 3000, -100, 1959)
        val net = toy.build()
        val track = listOf(41.001 to 29.01, 41.001 to 29.04, 41.0 to 29.05959)
        val (from, middle, to) = net.stopPoint
        fun points(vararg p: Point) = p.map { "%.6f %.6f".format(it.lat, it.lon) }
        fun drawn(board: Int, alight: Int) = points(*net.path(board, alight).toTypedArray())
        val along = points(*track.map { Point(it.first, it.second) }.toTypedArray())
        assertEquals(points(from) + along + points(middle), drawn(0, 1))
        assertEquals(points(middle, to), drawn(1, 2))
        assertEquals(points(from) + along + points(middle, to), drawn(0, 2))
    }

    @Test fun shortTripsAreWalkedAndFarPlacesAreNotFound() {
        val (a, b) = listOf(0, 900).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 90), 600 to ALL)
        assertTrue(plan(a, b, at(10, 0)).first().legs.single() is Walk)
        assertTrue(Router(toy.build()).plan(toy.stops[0], Point(41.5, 28.2), SATURDAY, 0).isEmpty())
    }

    @Test fun aLongerWalkIsOfferedOnlyWhenItCompetes() {
        val (a, b) = listOf(0, 1700).map(toy::stop) // 32 minutes on foot
        fun offered(rideMinutes: Int): List<Boolean> {
            val net = Toy().apply { listOf(0, 1700).forEach(::stop); line(listOf(0, 1), listOf(0, rideMinutes), 600 to ALL) }.build()
            return Router(net).plan(toy.stops[a], toy.stops[b], SATURDAY, at(10, 0)).map { it.rides.isEmpty() }
        }
        assertEquals(listOf(false, true), offered(25))
        assertEquals(listOf(false, true), offered(40)) // it arrives first, but comes last
        assertEquals(listOf(false), offered(10))
    }

    @Test fun aLongWalkDoesNotHideALaterRide() {
        val (a, b) = listOf(0, 1700).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 5), 720 to ALL)
        val found = plan(a, b, at(10, 0))
        assertEquals(listOf(false, true), found.map { it.rides.isEmpty() })
        assertEquals((1700 * 1.3 / 1.15).toInt() / 60, found[1].walkTime / 60)
        assertEquals(0, found[0].walkTime)
    }

    private fun Router.from(metresEast: Int, to: Int, time: Int) = plan(Point(41.0, 29.0 + metresEast / 83_900.0), toy.stops[to], SATURDAY, time)

    @Test fun getsOnWhereTheSameBusIsNearest() {
        val (a, b, c) = listOf(0, 400, 8000).map(toy::stop)
        toy.line(listOf(a, b, c), listOf(0, 1, 20), 620 to ALL)
        val net = toy.build()
        val j = Router(net).from(500, c, at(10, 0)).single()
        assertEquals(b, net.patternStops[j.rides.single().board])
        assertEquals(at(10, 21) - 100 * 1.3 / 1.15, j.start.toDouble(), 2.0)
        assertEquals(at(10, 40), j.end)
    }

    @Test fun doesNotWaitForTheBusWhereItHasAlreadyLeft() {
        val (near, far, c) = listOf(100, 700, 8000).map(toy::stop)
        toy.line(listOf(near, far, c), listOf(0, 15, 30), 600 to ALL)
        val net = toy.build()
        val j = Router(net).from(0, c, at(10, 1)).single { it.rides.isNotEmpty() }
        assertEquals(far, net.patternStops[j.rides.single().board])
        assertEquals(at(10, 30), j.end)
    }

    @Test fun getsOffWhereTheWalkIsShort() {
        val (a, b, c) = listOf(0, 8000, 8600).map(toy::stop)
        toy.line(listOf(a, b, c), listOf(0, 20, 28), 600 to ALL)
        val net = toy.build()
        // From b it is 8.8 minutes to the goal and from c 2.5, so the bus takes 8 minutes to save 6 on foot.
        val j = Router(net).plan(toy.stops[a], Point(41.0, 29.0 + 8470 / 83_900.0), SATURDAY, at(9, 55)).first()
        assertEquals(c, net.patternStops[j.rides.single().alight])
        assertEquals(at(10, 28), j.rides.single().end)
    }

    @Test fun changesWhereTheWalkIsShort() {
        val (a, b, c, d, e) = listOf(0, 8000, 8900, 9000, 16000).map(toy::stop)
        val b2 = toy.stop(8300)
        toy.line(listOf(a, b, c), listOf(0, 10, 13), 600 to ALL)
        toy.line(listOf(b2, d, e), listOf(0, 2, 15), 630 to ALL)
        val net = toy.build()
        val j = plan(a, e, at(10, 0)).first()
        assertEquals(listOf(c, d), listOf(net.patternStops[j.rides[0].alight], net.patternStops[j.rides[1].board]))
        assertEquals(at(10, 45), j.end)
        j.legs.zipWithNext { x, y -> assertTrue(x.end <= y.start) }
    }

    @Test fun littleWalkingComesBeforeALittleTime() {
        val (near, far, c) = listOf(100, 900, 9000).map(toy::stop)
        toy.line(listOf(far, c), listOf(0, 20), 620 to ALL)
        toy.line(listOf(near, c), listOf(0, 25), 618 to ALL)
        val net = toy.build()
        val found = Router(net).from(0, c, at(10, 0))
        assertEquals(listOf(near, far), found.map { net.patternStops[it.rides.single().board] })
        assertTrue(found[0].end > found[1].end)
    }

    @Test fun aChangeMustSaveMoreThanAFewMinutes() {
        val (far, near, hub, c) = listOf(500, 100, 4000, 9000).map(toy::stop)
        toy.line(listOf(far, c), listOf(0, 30), 620 to ALL)
        toy.line(listOf(near, hub), listOf(0, 10), 620 to ALL)
        toy.line(listOf(hub, c), listOf(0, 14), 640 to ALL)
        assertEquals(1, Router(toy.build()).from(0, c, at(10, 0)).first().rides.size)
    }

    @Test fun aDirectRideComesFirstUnlessAChangeSavesALot() {
        val (a, hub, c) = listOf(0, 4000, 9000).map(toy::stop)
        toy.line(listOf(a, c), listOf(0, 45), 600 to ALL)
        toy.line(listOf(a, hub), listOf(0, 10), 600 to ALL)
        toy.line(listOf(hub, c), listOf(0, 20), 613 to ALL)
        assertEquals("12 minutes are not worth a change", listOf(1, 2), Router(toy.build()).from(a, c, at(10, 0)).filter { it.rides.isNotEmpty() }.map { it.rides.size })
        val slow = Toy()
        val (d, mid, e) = listOf(0, 4000, 9000).map(slow::stop)
        slow.line(listOf(d, e), listOf(0, 52), 600 to ALL)
        slow.line(listOf(d, mid), listOf(0, 10), 600 to ALL)
        slow.line(listOf(mid, e), listOf(0, 20), 613 to ALL)
        assertEquals("19 minutes are", 2, Router(slow.build()).plan(slow.stops[d], slow.stops[e], SATURDAY, at(10, 0)).first().rides.size)
    }

    @Test fun aLongWalkIsNotThePriceOfAChangeLess() {
        val (far, near, hub, c) = listOf(1200, 100, 5000, 12000).map(toy::stop) // 22 minutes on foot, or 2
        toy.line(listOf(far, c), listOf(0, 25), 625 to ALL)
        toy.line(listOf(near, hub), listOf(0, 10), 610 to ALL)
        toy.line(listOf(hub, c), listOf(0, 24), 626 to ALL)
        assertEquals(2, Router(toy.build()).from(0, c, at(10, 0)).first().rides.size)
    }

    @Test fun linesThatDoAsWell() {
        val (a, b, c) = listOf(0, 8000, 16000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 600 to ALL)
        toy.line(listOf(a, b), listOf(0, 10), 605 to ALL) // in time for the change
        toy.line(listOf(a, b), listOf(0, 16), 603 to ALL) // too slow for it
        toy.line(listOf(b, c), listOf(0, 10), 616 to ALL)
        toy.line(listOf(b, c), listOf(0, 10), 608 to ALL) // has left
        toy.line(listOf(b, c), listOf(0, 10), 622 to ALL)
        toy.line(listOf(b, c), listOf(0, 10), 640 to ALL) // much later
        val net = toy.build()
        val first = Ride(0, net.tripsFrom[0], net.stopsFrom[0], net.stopsFrom[0] + 1, at(10, 0), at(10, 10))
        val second = Ride(3, net.tripsFrom[3], net.stopsFrom[3], net.stopsFrom[3] + 1, at(10, 16), at(10, 26))
        val board = Board(net)
        val j = Journey(listOf(first, second))
        assertEquals(listOf("L1"), board.asGood(j, 0, SATURDAY))
        assertEquals(listOf("L5"), board.asGood(j, 1, SATURDAY))
        assertEquals("nothing comes after it", listOf("L1", "L2"), board.asGood(Journey(listOf(first)), 0, SATURDAY))
    }

    private fun by(a: Int, b: Int, deadline: Int, time: Int = 0) = Router(toy.build()).planBy(toy.stops[a], toy.stops[b], SATURDAY, deadline, time)

    @Test fun theLastBusThatIsInTime() {
        val (a, b) = listOf(0, 8000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 20), 500 to ALL, 510 to ALL, 520 to ALL, 530 to ALL)
        val j = by(a, b, at(9, 0)).single()
        assertEquals(at(8, 40) to at(9, 0), j.start to j.end)
        assertEquals("a minute less is one bus earlier", at(8, 30), by(a, b, at(8, 59)).single().start)
        assertTrue("they have all left", by(a, b, at(9, 0), time = at(8, 41)).isEmpty())
    }

    @Test fun inTimeWithAChangeAndWithoutALongWait() {
        val (a, b, c) = listOf(0, 8000, 16000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 480 to ALL, 510 to ALL)
        toy.line(listOf(b, c), listOf(0, 10), 520 to ALL, 525 to ALL, 540 to ALL) // the first one leaves as the other arrives
        val j = by(a, c, at(9, 15)).single()
        assertEquals(listOf(at(8, 30), at(8, 45)), j.rides.map { it.start }) // and not at nine
        assertEquals("the earlier one, because 8:40 is too tight", at(8, 0), by(a, c, at(8, 50)).single().start)
    }

    @Test fun gettingOffCloserIsNeverTooLate() {
        val (a, b, c) = listOf(0, 8000, 8900).map(toy::stop)
        toy.line(listOf(a, b, c), listOf(0, 20, 40), 500 to ALL) // it is slow at the end: on foot from b, one is there at 8:57
        val net = toy.build()
        fun off(deadline: Int) = Router(net).planBy(toy.stops[a], Point(41.0, 29.0 + 8880 / 83_900.0), SATURDAY, deadline, 0)
            .single().rides.single().let { net.patternStops[it.alight] }
        assertEquals("less walking", c, off(at(9, 5)))
        assertEquals("but in time", b, off(at(8, 58)))
    }

    /** Whoever leaves with the last journey is in time, and nobody who leaves later is: the two searches agree. */
    @Test fun bothWaysToSearchAgree() {
        val random = java.util.Random(1)
        var trips = 0
        repeat(80) {
            val toy = Toy()
            val stops = List(8) { toy.stop(it * 3000) } // too far apart to walk
            repeat(10) {
                val way = stops.shuffled(random).take(2 + random.nextInt(4))
                val times = way.indices.runningFold(0) { t, _ -> t + 3 + random.nextInt(12) }.take(way.size)
                toy.line(way, times, *Array(1 + random.nextInt(5)) { 420 + random.nextInt(240) to ALL })
            }
            val router = Router(toy.build())
            val (a, b) = stops.shuffled(random).take(2).map { toy.stops[it] }
            val deadline = at(9, 0) + random.nextInt(7200)
            val last = router.planBy(a, b, SATURDAY, deadline, at(7, 0), limit = 50).maxOfOrNull { it.start }
            fun soonest(time: Int) = router.plan(a, b, SATURDAY, time, limit = 50).minOfOrNull { it.end } ?: Int.MAX_VALUE
            if (last == null) assertTrue("there is none", soonest(at(7, 0)) > deadline) else {
                trips++
                assertTrue("in time", soonest(last) <= deadline)
                assertTrue("later is too late", soonest(last + 1) > deadline)
            }
        }
        assertTrue("$trips", trips > 25)
    }

    @Test fun walkingAllTheWayEndsInTime() {
        val (a, b) = listOf(0, 700).map(toy::stop)
        val j = by(a, b, at(9, 0)).single()
        assertTrue(j.rides.isEmpty())
        assertEquals(at(9, 0), j.end)
        assertTrue("too late to walk", by(a, b, at(9, 0), time = at(8, 55)).isEmpty())
    }

    @Test fun inTimeAfterMidnight() {
        val (a, b) = listOf(0, 8000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 20), 1430 to ALL)
        val j = by(a, b, at(24, 30)).single()
        assertEquals(at(23, 50) to at(24, 10), j.start to j.end)
    }

    @Test fun fewChangesComeFirstAlsoWhenSomeoneMustBeThere() {
        val (a, hub, c) = listOf(0, 4000, 9000).map(toy::stop)
        toy.line(listOf(a, c), listOf(0, 45), 500 to ALL)
        toy.line(listOf(a, hub), listOf(0, 10), 510 to ALL)
        toy.line(listOf(hub, c), listOf(0, 20), 523 to ALL)
        assertEquals(listOf(1, 2), by(a, c, at(9, 10)).filter { it.rides.isNotEmpty() }.map { it.rides.size })
    }

    /** Two lines from one corner, which go to two hubs, and one that runs rarely. */
    @Test fun aLineThatRunsRarelyIsShownToo() {
        val (a, b, c, d) = listOf(0, 8000, 16000, 12000).map(toy::stop)
        val often = (420..720 step 10).map { it to ALL }.toTypedArray()
        toy.line(listOf(a, b), listOf(0, 20), 500 to ALL) // the usual one
        toy.line(listOf(a, d), listOf(0, 20), 430 to ALL, 590 to ALL) // it leaves 70 minutes before, and then too late
        toy.line(listOf(b, c), listOf(0, 20), *often)
        toy.line(listOf(d, c), listOf(0, 20), *often)
        val by = by(a, c, at(9, 20))
        assertEquals("last, and once", listOf(listOf(0, 2), listOf(1, 3)), by.map { j -> j.rides.map { it.pattern } })
        assertEquals(at(7, 10), by.last().start)
        val now = plan(a, c, at(8, 0))
        assertEquals("the same for leaving", listOf(at(8, 20), at(9, 50)), now.map { it.start })
        assertEquals("not more than an hour and a half", 1, plan(a, c, at(7, 0)).count { it.start > at(7, 10) && it.rides[0].pattern == 0 })
        assertEquals("the first screen needs only one", 1, Router(toy.build()).plan(toy.stops[a], toy.stops[c], SATURDAY, at(8, 0), rare = false).size)
    }

    @Test fun aRareLineWithMoreChangesIsNotShown() {
        val (a, b, c) = listOf(0, 8000, 16000).map(toy::stop)
        toy.line(listOf(a, c), listOf(0, 40), 500 to ALL)
        toy.line(listOf(a, b), listOf(0, 20), 430 to ALL)
        toy.line(listOf(b, c), listOf(0, 20), 455 to ALL)
        assertEquals(listOf(0), by(a, c, at(9, 20)).flatMap { j -> j.rides.map { it.pattern } })
    }

    /** What Android says when a phone is turned by [yaw] to the east and then lifted by [lift] degrees. */
    private fun turned(yaw: Double, lift: Double): FloatArray {
        val (s, c) = Math.toRadians(yaw).let { kotlin.math.sin(it) to kotlin.math.cos(it) }
        val (u, l) = Math.toRadians(lift).let { kotlin.math.sin(it) to kotlin.math.cos(it) }
        // The columns are where the right, the upper edge and the screen of the phone point, as east, north and up.
        return doubleArrayOf(c, s * l, -s * u, -s, c * l, -c * u, 0.0, u, l).map { it.toFloat() }.toFloatArray()
    }

    @Test fun thePhonePointsWhereItsOwnerLooks() {
        for (yaw in listOf(0.0, 75.0, 180.0, 290.0)) for (lift in listOf(0.0, 40.0, 90.0, 110.0)) {
            val h = headingOf(turned(yaw, lift))!!
            assertEquals("$yaw lifted $lift", 0.0, (h - yaw + 540) % 360 - 180, 0.01)
        }
    }

    @Test fun aNeedleIsCalmAndTakesTheShortWay() {
        val needle = Needle()
        assertEquals(355.0, needle.turn(355.0)!!, 1e-6)
        assertEquals("it only trembles", null, needle.turn(357.0))
        val way = (1..40).mapNotNull { needle.turn(20.0) }
        assertTrue("through north", way.all { it > 354 || it < 21 })
        assertEquals(20.0, way.last(), 2.5)
    }

    @Test fun whatToTakeAfterMissingARide() {
        val (a, b, c) = listOf(0, 8000, 16000).map(toy::stop)
        toy.line(listOf(a, b, c), listOf(0, 10, 20), 600 to ALL, 660 to ALL)
        toy.line(listOf(a, c), listOf(0, 10), 610 to ALL) // does not stop at b
        toy.line(listOf(b, a), listOf(0, 10), 620 to ALL) // goes the other way
        toy.line(listOf(a, b), listOf(0, 10), 600 to ALL, 630 to ALL) // another line that helps
        val net = toy.build()
        val board = Board(net)
        val ride = Router(net).plan(toy.stops[a], toy.stops[b], SATURDAY, at(10, 0)).first().rides.single()
        fun after(r: Ride) = board.after(r, SATURDAY)!!.let { it.line.name to it.time }
        assertEquals("L3" to at(10, 30), after(ride))
        assertEquals("L0" to at(11, 0), after(ride.copy(start = at(10, 30))))
        assertEquals(at(34, 0), board.after(ride.copy(start = at(11, 0)), SATURDAY)!!.time) // the next morning
    }

    @Test fun afterTheLastRideThereIsNone() {
        val (a, b) = listOf(0, 8000).map(toy::stop)
        toy.line(listOf(a, b), listOf(0, 10), 600 to 32) // Saturdays only
        val net = toy.build()
        val ride = Router(net).plan(toy.stops[a], toy.stops[b], SATURDAY, at(9, 0)).single().rides.single()
        assertEquals(null, Board(net).after(ride, SATURDAY))
    }
}

class ComingTest {
    private val now = LocalDateTime.of(2026, 12, 19, 10, 0, 0)
    private val toy = Toy()
    private val stops = listOf(0, 1000, 2000, 3000, 4000, 5000).map(toy::stop)
    private val net: Network
    private val ride: Ride

    init {
        toy.line(stops, listOf(0, 5, 10, 15, 20, 25), 595 to ALL, 620 to ALL, code = "9_D_D0")
        toy.line(stops.take(5), listOf(0, 5, 10, 15, 20), 700 to ALL, code = "9_D_D1") // ends one stop early
        net = toy.build()
        ride = Ride(0, 0, 3, 5, at(10, 10), at(10, 20)) // from the fourth stop to the last
    }

    private fun bus(stop: Int, age: Long = 0, route: String = "9_D_D0") =
        Bus(toy.stops[stop], route, "", "S$stop", now.minusSeconds(age))

    private fun coming(vararg buses: Bus, starts: List<Int> = emptyList()) = Live.coming(net, ride, buses.toList(), now, starts)

    @Test fun busesOnTheirWayWithStopsAndMinutes() {
        val found = coming(bus(1), bus(2, age = 60), bus(4), bus(5))
        assertEquals(listOf(1, 2), found.map { it.stops }) // the two that have passed are gone
        assertEquals(listOf(4 * 60, 10 * 60), found.map { it.seconds })
    }

    @Test fun aBusThatEndsEarlyOrGoesTheOtherWayDoesNotCount() {
        assertTrue(coming(bus(1, route = "9_D_D1"), bus(1, route = "9_G_D0")).isEmpty())
        assertEquals(1, coming(bus(1, route = "9_D_D77")).size) // not in the timetable, so it gets the benefit of the doubt
    }

    @Test fun busesAtTheFirstStopWaitForTheirDeparture() {
        val found = coming(bus(0), bus(0, age = 300), bus(0), starts = listOf(-30, 20 * 60))
        assertEquals(listOf(15 * 60, 35 * 60), found.map { it.seconds }) // two departures, so only two buses
        assertTrue(found.all { it.waiting && it.stops == 3 })
    }

    @Test fun aScreenReaderSpeaksOnlyWhenABusHasComeClearlyCloser() {
        // Every 15 seconds for 12 minutes, the text on the screen changes; it is spoken at 10, 5 and 2 minutes, and now.
        val spoken = (720 downTo 0 step 15).map { Live.stage(it) }.zipWithNext().count { (a, b) -> a != b }
        assertEquals(4, spoken)
        assertEquals(listOf(4, 3, 3, 2, 1, 0), listOf(11 * 60, 10 * 60, 6 * 60, 5 * 60, 2 * 60, 59).map(Live::stage))
    }

    @Test fun oldPositionsAreNotTakenForCurrentOnes() {
        assertEquals(0, coming(bus(3, age = 100)).single().seconds)
        assertTrue(coming(bus(3, age = 200)).isEmpty()) // was at the stop, and has left by now
        assertEquals(5 * 60 + 20, coming(bus(1, age = 280)).single().seconds)
        assertTrue(coming(bus(1, age = 601)).isEmpty())
    }
}

class TripsTest {
    private val home = Place("Ev, \"1. kat\"\t\n Çiçek Sk.", Point(41.0, 29.0))
    private val work = Place("İş", Point(41.1, 29.1))
    private val me = Place("My location", Point(41.05, 29.05), mine = true)

    @Test fun tripsSurviveAsText() {
        val trips = Trips()
        trips.used(Trip(home, work))
        trips.save(Trip(me, work), " Work\t★ ")
        val read = Trips(trips.toString())
        assertEquals(trips.toString(), read.toString())
        assertEquals("Work ★", read.saved.single().name.trim())
        assertEquals("Ev, \"1. kat\" Çiçek Sk.", read.recent.single().from.name)
        assertEquals(work, read.recent.single().to)
        assertTrue(read.saved.single().from.mine)
        assertFalse("where the phone was must not be kept", "41.05" in trips.toString())
        assertTrue(Trips("broken\nx\ty").saved.isEmpty() && Trips("").recent.isEmpty())
    }

    @Test fun theLastThreeAreKeptAndSavedOnesStay() {
        val trips = Trips()
        val others = (1..5).map { Trip(me, Place("P$it", Point(41.0 + it, 29.0))) }
        trips.save(others[0], "")
        assertEquals("P1", trips.saved.single().name) // without a name, it gets that of the destination
        others.forEach(trips::used)
        assertEquals(listOf("P5", "P4", "P3"), trips.recent.map { it.to.name })
        trips.used(Trip(me.copy(point = Point(40.0, 28.0)), others[3].to)) // from somewhere else, but the same trip
        assertEquals(listOf("P4", "P5", "P3"), trips.recent.map { it.to.name })
        trips.save(others[4], "Gym")
        trips.save(others[4], "Pool")
        assertEquals(listOf("P1", "Pool"), trips.saved.map { it.name })
        assertEquals(listOf("P4", "P3"), trips.recent.map { it.to.name })
        trips.forgetRecent()
        trips.remove(others[0])
        assertEquals("Pool", Trips(trips.toString()).saved.single().name)
        assertTrue(trips.recent.isEmpty())
    }
}

class TurnsTest {
    @Test fun ibbIsNeverAskedTooOften() {
        val turns = Turns()
        val lines = (1..30).map { "L$it" }
        val asked = ArrayList<Pair<Long, String>>()
        // Screens that change all the time, each with other lines, for ten minutes.
        for (step in 0L until 600) {
            val now = step * 1000
            turns.take(lines.shuffled(java.util.Random(step)).take(20), now).forEach { asked += now to it }
        }
        assertTrue(asked.size > 100)
        for ((now, line) in asked) {
            assertTrue(asked.count { it.first in now until now + 60_000 } <= Turns.PER_MINUTE)
            assertEquals(1, asked.count { it.second == line && it.first in now until now + 60_000 })
        }
    }

    @Test fun theFirstLinesComeFirst() {
        val turns = Turns()
        assertEquals(listOf("A", "B"), turns.take(listOf("A", "B", "A"), 0))
        assertEquals(listOf("C"), turns.take(listOf("A", "B", "C"), 15_000))
        assertEquals(listOf("A", "B"), turns.take(listOf("A", "B", "C"), 60_000))
        assertEquals((1..9).map { "L$it" }, turns.take((1..20).map { "L$it" }, 61_000))
    }
}

/** A stop in the middle of a line of 25 minutes, with another line and a way that ends before it. */
class StopsTest {
    private val toy = Toy()
    private val at = listOf(0, 1000, 2000, 3000, 4000, 5000).map(toy::stop)
    private val net: Network
    private val stops: Stops
    private val day = SATURDAY
    private val now = day.atTime(10, 0)

    init {
        // Leaves the fourth stop at 10:03, 10:13, 10:43 and 11:43.
        toy.line(at, listOf(0, 5, 10, 15, 20, 25), 588 to ALL, 598 to ALL, 628 to ALL, 688 to ALL, code = "9_D_D0")
        toy.line(at.take(3), listOf(0, 5, 10), 590 to ALL, code = "9_D_D1")
        toy.line(at.take(4), listOf(0, 5, 10, 15), 590 to ALL, code = "8_D_D0") // ends at the fourth stop
        toy.line(at.drop(3), listOf(0, 5, 10), 1435 to ALL, 5 to ALL, code = "7_G_D0") // around midnight
        net = toy.build()
        stops = Stops(net, Board(net))
    }

    private fun service() = stops.services(at[3], day, at(10, 0)).single()
    private fun bus(stop: Int, age: Long = 0, route: String = "9_D_D0") = Bus(toy.stops[stop], route, "", "S$stop", now.minusSeconds(age))
    private fun next(vararg buses: Bus) = stops.next(service(), buses.toList(), day, now).map { (if (it.bus == null) "" else "live ") + it.seconds / 60 }

    @Test fun withoutLiveBusesTheTimetableSpeaks() {
        assertEquals("L0", net.lines[service().line].name)
        assertEquals(listOf(3, 13, 43), stops.next(service(), null, day, now).map { it.seconds / 60 })
        assertEquals(listOf("3", "13", "43"), next())
    }

    @Test fun aLiveBusTakesThePlaceOfItsDeparture() {
        assertEquals(listOf("live 5", "13", "43"), next(bus(2))) // two minutes late
        assertEquals(listOf("live 5", "live 10", "43"), next(bus(1), bus(2)))
        // One comes in ten minutes. The departure at 10:03 should be on its way as well, but nobody has seen it.
        assertEquals(listOf("live 10", "43"), next(bus(1)))
    }

    @Test fun busesThatDoNotComeHereDoNotCount() {
        assertEquals(listOf("3", "13", "43"), next(bus(4), bus(1, route = "9_G_D0"), bus(1, route = "9_D_D1"), bus(1, age = 700)))
        assertEquals("live 10", next(bus(1, route = "9_D_D77")).first()) // a way that the timetable does not know
    }

    @Test fun aroundMidnight() {
        fun times(date: LocalDate, second: Int) = stops.services(at[3], date, second).flatMap { it.calls }.map { it.time - second }.filter { it >= 0 }
        assertEquals(listOf(300, 900), times(day, at(23, 50)))
        assertEquals(listOf(180), times(day.plusDays(1), at(0, 2)))
    }

    @Test fun onlyStopsWithSomethingNew() {
        // By day, all lines already leave from the nearest stop. Late in the evening, only the third one has any.
        val walks = listOf(at[1] to 100, at[2] to 200, at[3] to 300, at[5] to 400)
        fun found(second: Int, most: Int = 5) = stops.worthwhile(walks, day, second, most).map { it.stop to it.metres }
        assertEquals(listOf(at[1] to 100), found(at(9, 55)))
        assertEquals(listOf(at[3] to 300), found(at(23, 50)))
        assertTrue(found(at(9, 55), most = 0).isEmpty() && found(at(3, 0)).isEmpty())
    }

    @Test fun aStationIsNotCrowdedOutByBusStops() {
        val toy = Toy()
        val (a, b, c, metro, end) = listOf(0, 100, 200, 400, 9000).map(toy::stop)
        toy.stations += metro
        listOf(a, b, c, metro).forEach { toy.line(listOf(it, end), listOf(0, 20), 610 to ALL) }
        val net = toy.build()
        val walks = listOf(a to 50, b to 150, c to 250, metro to 450)
        fun found(most: Int) = Stops(net, Board(net)).worthwhile(walks, day, at(10, 0), most).map { it.stop }
        assertEquals(listOf(a, metro), found(2))
        assertEquals(listOf(a, b, c, metro), found(5))
    }

    /** The ride from the fourth stop to the last, planned for 10:03. */
    private fun ride() = Router(net).plan(toy.stops[3], toy.stops[5], day, at(10, 0)).first { it.rides.isNotEmpty() }.rides[0]

    @Test fun theBusThatCanStillBeCaught() {
        val buses = listOf(bus(1), bus(2)) // in ten and in five minutes
        fun caught(ready: Int) = stops.catch(ride(), buses, day, now, ready).let { (it.mine?.seconds ?: -1) / 60 to (it.missed?.seconds ?: -1) / 60 }
        assertEquals(5 to 0, caught(0))
        assertEquals(5 to 0, caught(6 * 60)) // a minute short: hurry
        assertEquals(10 to 5, caught(8 * 60))
        assertEquals(0 to 10, caught(20 * 60))
    }

    @Test fun theLiveBusOfAPlannedRide() {
        fun due(vararg buses: Bus) = stops.due(ride(), buses.toList(), day, now)?.let { it.seconds / 60 }
        assertEquals(at(10, 3), ride().start)
        assertEquals(5, due(bus(1), bus(2)))
        assertEquals(10, due(bus(1)))
        assertEquals(null, due(bus(0))) // twelve minutes late: more likely the next one
        assertEquals(null, due())
    }
}

class LiveTest {
    private val reply = "<x><GetHatOtoKonum_jsonResult>" +
        """[{"kapino":"C-373","boylam":"29.01229","enlem":"41.07884","hatkodu":"500T","guzergahkodu":"500T_D_D0",""" +
        """"hatad":"A","yon":"\u015E\u0130FA SONDURAK","son_konum_zamani":"2026-12-19 18:57:54","yakinDurakKodu":"113334"},""" +
        """{"kapino":"X","boylam":"0","enlem":"0","son_konum_zamani":"2026-12-19 18:57:54"}]""" +
        "</GetHatOtoKonum_jsonResult></x>"

    @Test fun readsBusesAndDropsThoseWithoutAPosition() {
        val bus = Live.parse(reply).single()
        assertEquals("ŞİFA SONDURAK", bus.towards)
        assertEquals("113334", bus.nearStop)
        assertEquals("C-373", bus.door)
        assertEquals(54, bus.seen.second)
    }

    @Test fun directionsAreComparedByRouteCode() {
        assertTrue(Live.sameDirection("500T_D_D12", "500T_D_D0"))
        assertFalse(Live.sameDirection("500T_G_D0", "500T_D_D0"))
    }

    @Test fun anEmptyListIsFineAndAnErrorPageIsNot() {
        assertTrue(Live.parse("<GetHatOtoKonum_jsonResult>[]</GetHatOtoKonum_jsonResult>").isEmpty())
        assertTrue(runCatching { Live.parse("<html>down</html>") }.isFailure)
    }
}

/** Two rides with a change: from the first stop to the fourth, then from a stop 200 metres on to the last. Nothing here is real but the clock. */
class FollowTest {
    private val toy = Toy()
    private val first = listOf(0, 1000, 2000, 3000).map(toy::stop)
    private val second = listOf(3200, 4200, 5200).map(toy::stop)
    private val net: Network
    private val journey: Journey
    private val goal: Point

    init {
        toy.line(first, listOf(0, 3, 6, 9), 610 to ALL, 625 to ALL)
        toy.line(second, listOf(0, 3, 6), 625 to ALL, 640 to ALL)
        net = toy.build()
        goal = Point(41.0, 29.0 + 5500 / 83_900.0)
        journey = Router(net).plan(east(-300), goal, SATURDAY, at(10, 0)).first { it.rides.size == 2 }
        // Leaves at 10:04:20, rides 10:10-10:19, walks 200 m, rides 10:25-10:31, walks 300 m.
        assertEquals(listOf(at(10, 10), at(10, 25)), journey.rides.map { it.start })
    }

    private fun east(metres: Int) = Point(41.0, 29.0 + metres / 83_900.0)
    private fun follow() = Follow(net, Board(net), journey, SATURDAY, goal)

    private class Alarm(val alert: Follow.Alert, val second: Int, val state: Follow.State)

    /** Follows from 10:00 on, every ten seconds, while [place] says where the phone is, in metres east of the first stop. */
    private fun run(f: Follow = follow(), from: Int = at(10, 0), place: (Int) -> Double?): List<Alarm> {
        val out = ArrayList<Alarm>()
        var fix: Fix? = null
        for (s in from..at(11, 30) step 10) {
            place(s)?.let { fix = Fix(Point(41.0, 29.0 + it / 83_900.0), s, 10f) }
            val state = f.at(s, fix)
            state.alert?.let { out += Alarm(it, s, state) }
            if (state.step == Follow.Step.ARRIVED) break
        }
        return out
    }

    /** Someone who does as planned, on a first bus that is [late] seconds late and a second one that leaves at [then]. */
    private fun traveller(late: Int, then: Int): (Int) -> Double = { s ->
        fun part(from: Int, to: Int, a: Double, b: Double) = a + (b - a) * ((s - from).toDouble() / (to - from)).coerceIn(0.0, 1.0)
        when {
            s < at(10, 10) + late -> part(at(10, 4) + 20, at(10, 10), -300.0, 0.0)
            s < at(10, 19) + late + 30 -> part(at(10, 10) + late, at(10, 19) + late, 0.0, 3000.0)
            s < then -> part(at(10, 19) + late + 30, at(10, 23) + late, 3000.0, 3200.0)
            s < then + 6 * 60 + 30 -> part(then, then + 6 * 60, 3200.0, 5200.0)
            else -> part(then + 6 * 60 + 30, then + 12 * 60, 5200.0, 5500.0)
        }
    }

    private val all = listOf(Follow.Alert.LEAVE, Follow.Alert.GET_OFF, Follow.Alert.CHANGE, Follow.Alert.GET_OFF)

    @Test fun asPlanned() {
        val found = run(place = traveller(0, at(10, 25)))
        assertEquals(all, found.map { it.alert })
        assertTrue(found[0].second in journey.start - 60..journey.start - 50)
        assertTrue("${found[1].second - at(10, 16)}", found[1].second in at(10, 16)..at(10, 18)) // between the last two stops
        assertEquals("L1" to at(10, 25), found[2].state.next!!.let { it.line.name to it.time })
        assertTrue(found[3].second in at(10, 28)..at(10, 30))
        assertTrue(found.drop(1).all { it.state.known })
    }

    @Test fun aLateBusDelaysTheAlertAndTheChange() {
        val found = run(place = traveller(600, at(10, 40)))
        assertEquals(all, found.map { it.alert })
        // The timetable has the bus at the last stop at 10:19. It gets there ten minutes later.
        assertTrue("${found[1].second - at(10, 26)}", found[1].second in at(10, 26)..at(10, 28))
        // The bus at 10:25 is gone; the next one leaves at 10:40.
        assertEquals("L1" to at(10, 40), found[2].state.next!!.let { it.line.name to it.time })
        assertTrue(found[3].second in at(10, 43)..at(10, 45))
    }

    @Test fun withoutAPositionTheTimetableSpeaks() {
        val found = run { null }
        assertEquals(all, found.map { it.alert })
        assertTrue("${found[1].second - at(10, 19)}", found[1].second in at(10, 16)..at(10, 18))
        assertTrue(found.drop(1).none { it.state.known })
    }

    @Test fun aPositionThatIsLostOnTheWayKeepsItsDelay() {
        val place = traveller(300, at(10, 40))
        val found = run { s -> place(s).takeIf { s < at(10, 18) || s > at(10, 30) } } // five minutes late, then nothing
        val off = found.first { it.alert == Follow.Alert.GET_OFF }
        assertTrue("${off.second - at(10, 24)}", off.second in at(10, 21)..at(10, 23))
        assertFalse(off.state.known)
        assertEquals(all, found.map { it.alert })
    }

    @Test fun startedOnTheBus() {
        val found = run(from = at(10, 13), place = traveller(0, at(10, 25)))
        assertEquals(all.drop(1), found.map { it.alert }) // "leave" would be nonsense by now
        val state = follow().at(at(10, 13), Fix(east(1000), at(10, 13), 10f))
        assertEquals(Follow.Step.RIDE, state.step)
        assertEquals(2, state.stops)
        assertEquals(6 * 60, state.seconds)
    }

    @Test fun waitingIsNotRiding() {
        // Still at the stop, long after the bus should have left: no bus came, and nobody got on.
        val f = follow()
        val found = run(f) { s -> traveller(0, at(10, 25))(minOf(s, at(10, 10))) }
        assertEquals(listOf(Follow.Alert.LEAVE), found.map { it.alert })
        val state = follow().run { (at(10, 0)..at(10, 15) step 10).map { at(it, Fix(if (it < at(10, 9)) east(-300) else east(0), it, 10f)) } }.last()
        assertEquals(Follow.Step.WAIT, state.step)
        assertEquals("L0" to at(10, 25), state.next!!.let { it.line.name to it.time })
    }

    @Test fun walkingAlongTheWayOfTheBusIsNotRiding() {
        // From a place 600 m along the line back to the first stop, at walking speed.
        val f = follow()
        val steps = (at(10, 4)..at(10, 9) step 10).map { f.at(it, Fix(east(600 - (it - at(10, 4)) * 115 / 100), it, 10f)).step }
        assertFalse(Follow.Step.RIDE in steps)
    }

    @Test fun aRoughOrOldPositionDoesNotCount() {
        val f = follow()
        assertFalse(f.at(at(10, 8), Fix(east(0), at(10, 8), 900f)).known)
        assertFalse(f.at(at(10, 9), Fix(east(0), at(10, 7), 10f)).known)
        assertTrue(f.at(at(10, 9), Fix(east(-200), at(10, 9), 10f)).known)
    }

    @Test fun theLiveBusMovesTheTimeToLeave() {
        val f = follow()
        val later = journey.start + 240
        val at = (at(10, 0)..at(10, 20) step 10).first { f.at(it, null, leave = later).alert == Follow.Alert.LEAVE }
        assertTrue(at in later - 60..later - 50)
    }

    @Test fun aJourneyAsNumbers() {
        assertEquals(journey, unpackJourney(journey.pack()))
        val walk = Journey(listOf(Walk(null, null, 100, 5, 90)))
        assertEquals(walk, unpackJourney(walk.pack()))
    }
}

/** Four streets around a block of 1000 by 500 metres, and one on the other side of a river. */
class StreetsTest {
    private val out = ByteArrayOutputStream()
    private fun number(v: Int) {
        var rest = v
        while (rest > 127) {
            out.write(rest and 127 or 128)
            rest = rest ushr 7
        }
        out.write(rest)
    }
    private fun step(v: Int) = number((v shl 1) xor (v shr 31))

    /** In 1/100,000 degree from 41.0 north, 29.0 east. */
    private fun point(north: Int, east: Int) = Point(41 + north * 1e-5, 29 + east * 1e-5)

    private val streets: Streets by lazy {
        val junctions = listOf(0 to 0, 0 to 1192, 450 to 0, 450 to 1192, 900 to 0, 900 to 1192)
        val pieces = listOf(Triple(0, 1, listOf()), Triple(0, 2, listOf()), Triple(1, 3, listOf(225 to 1192)), Triple(2, 3, listOf()), Triple(4, 5, listOf(1000 to 600)))
        out.write(ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(0x52545346).putInt(1).putInt(20261225)
            .putInt(junctions.size).putInt(pieces.size).putInt(pieces.sumOf { it.third.size }).array())
        var y = 0
        var x = 0
        for ((n, e) in junctions.map { 4_100_000 + it.first to 2_900_000 + it.second }) {
            step(n - y)
            step(e - x)
            y = n
            x = e
        }
        var last = 0
        for ((a, b, between) in pieces) {
            number(a - last)
            step(b - a)
            number(between.size)
            last = a
            var at = junctions[a]
            for (p in between) {
                step(p.first - at.first)
                step(p.second - at.second)
                at = p
            }
        }
        Streets(out.toByteArray())
    }

    private fun length(path: List<Point>) = path.zipWithNext { a, b -> a.metresTo(b) }.sum()

    @Test fun walksGoRoundTheBlock() {
        val from = point(10, 100) // beside the street in the south
        val to = point(440, 100) // beside the one in the north
        val reach = streets.Reach(from, 2000.0)
        val metres = reach.metres(to)!!
        assertEquals(11.1 + 83.9 + 500.4 + 83.9 + 11.1, metres, 2.0) // round by the west, not straight for 478 m
        val path = reach.path(to)
        assertEquals(from, path.first())
        assertEquals(to, path.last())
        assertEquals(metres, length(path), 3.0)
        // The other way round is shorter from a place further east, and has a bend.
        val east = point(440, 1100)
        assertEquals(reach.metres(east)!!, length(reach.path(east)), 3.0)
        assertEquals(length(reach.path(east)), length(streets.Reach(east, 2000.0).path(from)), 1.0)
    }

    @Test fun twoPlacesOnOneStreetAndThePlaceItself() {
        val reach = streets.Reach(point(0, 300), 2000.0)
        assertEquals(400 * 0.839, reach.metres(point(0, 700))!!, 1.5)
        assertEquals(400 * 0.839, length(reach.path(point(0, 700))), 1.5)
        assertEquals(0.0, reach.metres(point(0, 300))!!, 0.2)
    }

    @Test fun thereIsNoWayAcrossTheRiverOrBeyondTheLimit() {
        assertEquals(null, streets.Reach(point(450, 600), 9000.0).metres(point(900, 600)))
        assertEquals(null, streets.Reach(point(0, 600), 500.0).metres(point(450, 600)))
        val nowhere = point(5000, 5000)
        assertFalse(streets.Reach(point(0, 0), 500.0).knows(nowhere))
        assertFalse(streets.Reach(nowhere, 500.0).knows(point(0, 0)))
    }

    @Test fun aJourneyDoesNotWalkAcrossTheRiver() {
        val toy = Toy()
        toy.stops += listOf(point(450, 600), point(900, 600), point(0, 600))
        toy.line(listOf(2, 0), listOf(0, 5), 600 to ALL)
        val net = toy.build()
        fun plan(a: Int, b: Int, with: Streets?) = Router(net, with).plan(toy.stops[a], toy.stops[b], SATURDAY, at(10, 0))
        assertTrue(plan(0, 1, null).isNotEmpty())
        assertTrue(plan(0, 1, streets).isEmpty())
        val walk = plan(2, 0, streets).first { it.rides.isEmpty() }.legs.single() as Walk
        assertEquals(1492 + 10, walk.metres.toInt(), 12)
        assertEquals(toy.stops[2] to toy.stops[0], walk.path.first() to walk.path.last())
    }

    private fun assertEquals(expected: Int, found: Int, within: Int) = assertEquals(expected.toDouble(), found.toDouble(), within.toDouble())
}

/** Runs on the real timetable that ships with the app. */
class RealNetworkTest {
    private companion object {
        val net = Network(File("src/main/assets/network.bin").readBytes())
        val search = Search(net)
        val streets = Streets(File("src/main/assets/streets.bin").readBytes())
        val router = Router(net, streets)
    }

    private val monday = LocalDate.of(2026, 12, 21)

    private fun clock(s: Int) = "%02d:%02d".format(s / 3600, s / 60 % 60)

    private fun describe(j: Journey) = "${clock(j.start)}-${clock(j.end)} " + j.legs.joinToString(" > ") { l ->
        when (l) {
            is Walk -> "walk ${l.metres}m"
            is Ride -> "${net.line(l.pattern).name} ${net.stopName[net.patternStops[l.board]]} ${clock(l.start)}" +
                " - ${net.stopName[net.patternStops[l.alight]]} ${clock(l.end)}"
        }
    }

    private fun plan(from: String, to: String, time: Int, date: LocalDate = monday): List<Journey> {
        val a = search.places(from).first()
        val b = search.places(to).first()
        val began = System.nanoTime()
        val found = router.plan(a.point, b.point, date, time)
        println("ROUTE $from -> $to ${clock(time)} (${(System.nanoTime() - began) / 1_000_000} ms)")
        found.forEach { println("ROUTE    " + describe(it)) }
        for (j in found) {
            j.legs.zipWithNext { x, y -> assertTrue("legs overlap: ${describe(j)}", x.end <= y.start) }
            assertTrue(j.start >= time)
            assertTrue("ride goes nowhere", j.rides.all { it.alight > it.board && it.end >= it.start })
        }
        return found
    }

    private fun List<Journey>.uses(test: (Line) -> Boolean) = any { j -> j.rides.any { test(net.line(it.pattern)) } }

    @Test fun realJourneysThatAreInTime() {
        assertTrue("walks lead both ways", (0 until net.stopCount).all { s ->
            (net.walksFrom[s] until net.walksFrom[s + 1]).all { w ->
                val t = net.walkTo[w]
                (net.walksFrom[t] until net.walksFrom[t + 1]).any { net.walkTo[it] == s && net.walkSeconds[it] == net.walkSeconds[w] }
            }
        })
        val random = java.util.Random(3)
        val used = (0 until net.stopCount).filter { net.callsFrom[it + 1] - net.callsFrom[it] >= 3 }
        val plain = Router(net)
        var trips = 0
        var millis = 0L
        repeat(40) {
            val (a, b) = List(2) { net.stopPoint[used[random.nextInt(used.size)]] }
            val deadline = at(7 + random.nextInt(16), random.nextInt(60))
            val began = System.nanoTime()
            val found = plain.planBy(a, b, monday, deadline, at(5, 0))
            millis += (System.nanoTime() - began) / 1_000_000
            if (found.isNotEmpty()) trips++
            for (j in found) {
                assertTrue("in time: ${describe(j)}", j.end <= deadline && j.start >= at(5, 0))
                j.legs.zipWithNext { x, y -> assertTrue("legs overlap: ${describe(j)}", x.end <= y.start) }
                j.rides.zipWithNext { x, y -> assertTrue("too tight: ${describe(j)}", y.start - x.end >= Router.CHANGE_SECONDS) }
                for (r in j.rides) {
                    assertTrue("a ride that goes somewhere", r.alight > r.board)
                    assertEquals("times of one trip", net.time(r.trip, r.alight) - net.time(r.trip, r.board), r.end - r.start)
                }
            }
        }
        println("ROUTE BY $trips trips, ${millis / 40} ms each")
        assertTrue("$trips", trips > 30)
    }

    @Test fun realJourneys() {
        val toTaksim = plan("Kadıköy", "Taksim", at(8, 30))
        assertTrue(toTaksim.isNotEmpty() && toTaksim.first().end <= at(9, 40))
        assertTrue(toTaksim.any { it.rides.size > 1 })
        assertTrue(plan("Kadıköy", "Beşiktaş", at(17, 30)).uses { it.mode == Mode.FERRY })
        assertTrue(plan("Gebze", "Halkalı", at(10, 0)).uses { it.name == "Marmaray" })
        assertTrue(plan("Gayrettepe", "İstanbul Havalimanı", at(10, 0)).uses { it.name == "M11" })
        assertTrue(plan("Bostancı", "Büyükada", at(12, 0)).uses { it.mode == Mode.FERRY })
        assertTrue(plan("Sultanbeyli", "Avcılar", at(7, 0)).isNotEmpty())
        assertTrue(plan("Mecidiyeköy", "Zincirlikuyu", at(9, 0)).uses { it.name.startsWith("34") })
        plan("Taksim", "Kadıköy", at(2, 0), LocalDate.of(2026, 12, 20))
    }

    private fun pier(name: String) = net.stopPoint[net.stopName.indices.first { net.stopName[it] == name && net.stopMode[it] == Mode.FERRY }]
    private fun stopAt(name: String) = net.stopPoint[net.stopName.indexOf(name)]

    @Test fun nobodyWalksAcrossTheBosphorus() {
        for ((a, b) in listOf(stopAt("Anadolu Hisarı") to stopAt("Rumeli Hisarı"), pier("Üsküdar") to pier("Beşiktaş"))) {
            assertTrue(a.metresTo(b) < 1700)
            assertEquals(null, streets.Reach(a, 5200.0).metres(b))
            for (hour in listOf(3, 9, 18, 23)) {
                val found = router.plan(a, b, monday, at(hour, 0))
                assertTrue(found.none { it.rides.isEmpty() })
                assertTrue(found.isNotEmpty() || hour == 3)
            }
        }
        // Eminönü and Karaköy have a bridge between them.
        val overTheBridge = streets.Reach(pier("Eminönü"), 5200.0).metres(pier("Karaköy"))!!
        println("WALK Eminönü - Karaköy ${overTheBridge.toInt()} m, straight ${pier("Eminönü").metresTo(pier("Karaköy")).toInt()} m")
        assertTrue(overTheBridge in 600.0..1800.0)
    }

    /** The way on foot between two stops on both sides of a road, which share a name. */
    private fun across(name: String): Double? {
        val stops = (0 until net.stopCount).filter { net.stopName[it] == name }.map { net.stopPoint[it] }
        val (a, b) = stops.flatMap { a -> stops.map { a to it } }.filter { (a, b) -> a !== b }.minBy { (a, b) -> a.metresTo(b) }
        assertTrue("$name: ${a.metresTo(b)}", a.metresTo(b) in 25.0..80.0)
        return streets.Reach(a, 1200.0).metres(b)
    }

    @Test fun stopsTouchTheStreetsBesideThemButNotThoseAcrossAHighway() {
        // The nearest street is a path here, which meets the road between the two stops only far away.
        for (name in listOf("Kandilli Kız Anadolu Lisesi", "Beykoz Sahil Boyu")) assertTrue(name, across(name)!! < 120)
        // Two sides of a highway, without a crossing on the map.
        for (name in listOf("Maksi Yeni Sanayi", "İSTOÇ Oto Market", "Meşrutiyet Köyü Sapağı")) assertEquals(name, null, across(name))
    }

    @Test fun nearlyAllStopsAreNextToAStreet() {
        val used = (0 until net.stopCount).filter { net.callsFrom[it + 1] > net.callsFrom[it] }
        val reach = streets.Reach(stopAt("Taksim"), 500.0)
        val off = used.filter { !reach.knows(net.stopPoint[it]) }
        println("WALK ${off.size} of ${used.size} stops are not near a street: " + off.take(12).map { net.stopName[it] })
        assertTrue(off.size < used.size / 100)
        // The links between stops were measured along the same streets.
        var compared = 0
        var different = 0
        for (s in used.filter { it % 40 == 0 && net.stopMode[it] == Mode.BUS }) {
            val from = streets.Reach(net.stopPoint[s], 1200.0)
            for (w in net.walksFrom[s] until net.walksFrom[s + 1]) {
                val metres = from.metres(net.stopPoint[net.walkTo[w]]) ?: continue
                if (net.stopPoint[s].metresTo(net.stopPoint[net.walkTo[w]]) < 30) continue
                compared++
                if (Math.abs(metres / Router.WALK_SPEED - net.walkSeconds[w]) > 4) different++
            }
        }
        println("WALK $compared links compared, $different differ")
        assertTrue(compared > 500 && different <= compared / 100)
    }

    @Test fun afterThe15SKComesThe15S() {
        val friday = LocalDate.of(2026, 12, 25)
        fun stop(code: String) = net.stopPoint[net.stopCode.indexOf(code)]
        val ride = router.plan(stop("220251"), stop("220211"), friday, at(19, 15)).flatMap { it.rides }
            .first { net.line(it.pattern).name == "15SK" }
        assertEquals("19:20", clock(ride.start))
        val next = Board(net).after(ride, friday)!!
        assertEquals("15S 19:30", "${next.line.name} ${clock(next.time)}")
    }

    @Test fun aLiveBusOnARealRide() {
        val pattern = net.patternCode.indexOf("11H_D_D0")
        fun position(code: String) = net.stopsFrom[pattern] + net.stopsOf(pattern).indexOfFirst { net.stopCode[it] == code }
        val board = position("220411") // Köşk
        val alight = position("219421")
        // The Friday bus that the timetable has at Köşk at 19:09.
        val trip = (net.tripsFrom[pattern] until net.tripsFrom[pattern + 1])
            .first { net.tripDays[it].toInt() and 16 != 0 && net.time(it, board) >= at(19, 0) }
        val ride = Ride(pattern, trip, board, alight, net.time(trip, board), net.time(trip, alight))
        assertEquals("19:09", clock(ride.start))
        // Ten stops before Köşk at 19:00, as in the timetable.
        val back = net.patternStops[board - 10]
        val now = LocalDate.of(2026, 12, 25).atTime(19, 0)
        val bus = Bus(net.stopPoint[back], net.patternCode[pattern], "", net.stopCode[back], now)
        val found = Live.coming(net, ride, listOf(bus), now, emptyList()).single()
        assertEquals(10, found.stops)
        assertTrue("${found.seconds} s", found.seconds in 7 * 60..10 * 60)
    }

    /** Where someone is who makes a journey as planned, only [late] seconds later from the first ride on. */
    private fun whereabouts(j: Journey, from: Point, late: Int, second: Int): Point {
        fun along(path: List<Point>, part: Double): Point {
            val steps = path.zipWithNext { a, b -> a.metresTo(b) }
            var left = steps.sum() * part.coerceIn(0.0, 1.0)
            for ((i, step) in steps.withIndex()) {
                if (left <= step && step > 0) return Point(path[i].lat + (path[i + 1].lat - path[i].lat) * left / step, path[i].lon + (path[i + 1].lon - path[i].lon) * left / step)
                left -= step
            }
            return path.last()
        }
        var last = from
        var rides = 0
        for (l in j.legs) {
            val then = second - if (rides > 0 || l is Ride) late else 0
            if (then < l.start) return last
            when (l) {
                is Walk -> {
                    if (then < l.end) return along(l.path, (then - l.start).toDouble() / (l.end - l.start))
                    last = l.path.last()
                }
                is Ride -> {
                    rides++
                    fun time(at: Int) = l.start + net.offset(l.trip, at) - net.offset(l.trip, l.board)
                    for (at in l.board until l.alight) if (then < time(at + 1)) return along(net.path(at, at + 1), (then - time(at)).toDouble() / (time(at + 1) - time(at)))
                    last = net.stopPoint[net.patternStops[l.alight]]
                }
            }
        }
        return last
    }

    @Test fun theCompanionOnRealTrips() {
        val random = java.util.Random(5)
        val used = (0 until net.stopCount).filter { net.callsFrom[it + 1] - net.callsFrom[it] > 5 }
        val board = Board(net)
        val problems = ArrayList<String>()
        var trips = 0
        var rides = 0
        while (trips < 60) {
            val from = net.stopPoint[used[random.nextInt(used.size)]]
            val to = net.stopPoint[used[random.nextInt(used.size)]]
            if (from.metresTo(to) !in 3000.0..20000.0) continue
            val j = router.plan(from, to, monday, at(9, 0) + random.nextInt(36_000)).firstOrNull { it.rides.isNotEmpty() } ?: continue
            trips++
            for ((late, positions) in listOf(0 to true, 600 to true, 0 to false)) {
                val follow = Follow(net, board, j, monday, to)
                val alerts = ArrayList<Pair<Follow.Alert, Int>>()
                for (s in j.start - 120..j.end + late + 600 step 10) {
                    val fix = if (positions) Fix(whereabouts(j, from, late, s), s, 15f) else null
                    follow.at(s, fix).alert?.let { alerts += it to s }
                }
                val wanted = listOf(Follow.Alert.LEAVE) + j.rides.indices.flatMap { listOfNotNull(Follow.Alert.GET_OFF, Follow.Alert.CHANGE.takeIf { _ -> it < j.rides.size - 1 }) }
                val name = "${if (positions) "$late s late" else "no GPS"}: ${describe(j)}"
                if (alerts.map { it.first } != wanted) problems += "$name: ${alerts.map { "${it.first} ${clock(it.second)}" }}"
                else alerts.filter { it.first == Follow.Alert.GET_OFF }.zip(j.rides).forEach { (alert, ride) ->
                    rides++
                    // Never after the stop, and not long before it: on the last stretch, or at most three minutes ahead.
                    val before = ride.start + net.offset(ride.trip, ride.alight - 1) - net.offset(ride.trip, ride.board)
                    val there = ride.end + late
                    if (alert.second > there || alert.second < minOf(before + late, there - 180) - 20) {
                        problems += "$name: get off at ${clock(there)}, said at ${clock(alert.second)}"
                    }
                }
            }
        }
        println("FOLLOW $trips trips, $rides rides, ${problems.size} problems")
        problems.take(12).forEach { println("FOLLOW   $it") }
        assertTrue(problems.size <= 3)
    }

    @Test fun whatComesToARealStop() {
        val stops = Stops(net, Board(net))
        val began = System.nanoTime()
        val near = stops.worthwhile(router.stopsNear(stopAt("Taksim"), 690.0), monday, at(18, 0), 5)
        println("STOPS (${(System.nanoTime() - began) / 1_000_000} ms) " + near.map { n -> "${net.stopName[n.stop]} ${n.metres} m: " + n.services.take(3).map { "${net.lines[it.line].name} ${clock(it.calls.first { c -> c.time >= at(18, 0) }.time)}" } })
        assertEquals(5, near.size)
        assertTrue(near.zipWithNext().all { (a, b) -> a.metres <= b.metres })
        assertTrue(near.any { n -> n.services.any { net.lines[it.line].name == "M2" } })
        // The same departures as in the timetable of the line.
        val stop = net.stopCode.indexOf("220411") // Köşk
        val service = stops.services(stop, LocalDate.of(2026, 12, 25), at(19, 0)).first { net.lines[it.line].name == "11H" }
        assertEquals("19:09", clock(service.calls.first { it.time >= at(19, 0) }.time))
    }

    private val places by lazy { Places(File("src/main/assets/places.bin").readBytes()) }

    @Test fun placesAreFoundByNameAndDistrict() {
        fun near(query: String, lat: Double, lon: Double) {
            val began = System.nanoTime()
            val found = places.find(query)
            println("PLACE $query (${(System.nanoTime() - began) / 1_000_000} ms): " + found.take(3).map { "${it.name}, ${it.kind}, ${it.district}" })
            assertTrue("$query: ${found.firstOrNull()?.name}", found.first().point.metresTo(Point(lat, lon)) < 700)
        }
        assertTrue(places.size > 100_000)
        near("galata kulesi", 41.0256, 28.9742)
        near("Zorlu Center", 41.0675, 29.0169)
        assertEquals("Acıbadem Maslak Hastanesi", places.find("acibadem maslak hast").first().name)
        near("sultanahmet camii", 41.0054, 28.9768)
        near("blue mosque", 41.0054, 28.9768)
        places.find("bahariye cad kadikoy").first().let { assertEquals("Bahariye Caddesi, Kadıköy", "${it.name}, ${it.district}") }
        assertTrue(places.find("a").isEmpty() && places.find("qqqqq").isEmpty())
    }

    @Test fun lineNamesHaveTheirTurkishLetters() {
        val broken = (net.lines.map { it.name } + net.patternCode).filter { n -> n.any { it in "ÃÅÄ" } }
        assertTrue(broken.toString(), broken.isEmpty())
        assertEquals("130Ş", net.lines[search.lines("130Ş").first()].name)
        assertEquals("11ÜS", net.lines[search.lines("11us").first()].name)
    }

    @Test fun namesAreNotInCapitals() {
        val shouting = net.stopName.filter { n -> n.length > 8 && n.none { it.isLowerCase() } }.distinct()
        assertTrue(shouting.toString(), shouting.size < 20)
        assertTrue("Kadıköy" in net.stopName && "Beşiktaş" in net.stopName)
        assertTrue(net.stopName.none { '\u0307' in it }) // the dot that a careless lowering of the Turkish capital I leaves
    }

    @Test fun aWeekOfDepartures() {
        val board = Board(net)
        for (name in listOf("500T", "14R", "M5", "Marmaray")) {
            // IETT also runs a weekend bus called M5.
            val way = board.directions(net.lines.indexOfLast { it.name == name })[0]
            val stop = net.stopsOf(way.main)[0]
            val week = board.week(way.patterns, stop)
            println("WEEK $name " + week.map { "${it.first}-${it.last}: ${it.times.size}" })
            assertTrue(week.all { it.times.size > 50 })
            assertEquals((0..6).toList(), week.flatMap { it.first..it.last })
            // The same times as the next departures on the line screen.
            val next = board.next(way.patterns, stop, monday, at(12, 0), 3).map { it / 60 }
            assertEquals(next, week[0].times.filter { it >= at(12, 0) }.take(3).map { it / 60 })
        }
    }

    @Test fun railAndMetrobusLinesFollowTheirTracks() {
        val metrobus = setOf("34", "34A", "34AS", "34B", "34BZ", "34C", "34G", "34Z")
        assertTrue(net.lines.map { it.name }.containsAll(metrobus))
        for (p in 0 until net.patternCount) {
            val line = net.line(p)
            if (line.mode != Mode.METRO && line.mode != Mode.RAIL && line.name !in metrobus) continue
            for (at in net.stopsFrom[p] until net.stopsFrom[p + 1] - 1) {
                val a = net.stopPoint[net.patternStops[at]]
                val b = net.stopPoint[net.patternStops[at + 1]]
                val path = net.path(at, at + 1)
                val name = "${net.line(p).name} ${net.stopName[net.patternStops[at]]} - ${net.stopName[net.patternStops[at + 1]]}"
                assertEquals(name, listOf(a, b), listOf(path.first(), path.last()))
                val length = path.zipWithNext { x, y -> x.metresTo(y) }.sum()
                assertTrue("$name: $length m", length < 2.5 * a.metresTo(b) + 750)
            }
            // Drawn straight, there would be one point for each stop.
            val whole = net.path(net.stopsFrom[p], net.stopsFrom[p + 1] - 1)
            assertTrue("${net.line(p).name}: ${whole.size} points", whole.size > net.stopsOf(p).size)
        }
    }

    @Test fun busesFollowTheirRoads() {
        val metrobus = setOf("34", "34A", "34AS", "34B", "34BZ", "34C", "34G", "34Z")
        var rides = 0
        var straight = 0
        for (p in 0 until net.patternCount) {
            if (net.line(p).mode != Mode.BUS || net.line(p).name in metrobus) continue
            for (at in net.stopsFrom[p] until net.stopsFrom[p + 1] - 1) {
                val path = net.path(at, at + 1)
                rides++
                if (path.size <= 2) {
                    straight++
                    continue
                }
                val name = "${net.line(p).name} ${net.stopName[net.patternStops[at]]} - ${net.stopName[net.patternStops[at + 1]]}"
                // Buses do make long loops to turn round, up to 6 km between two stops.
                val length = path.zipWithNext { a, b -> a.metresTo(b) }.sum()
                assertTrue("$name: $length m", length < 3 * path.first().metresTo(path.last()) + 5000)
            }
        }
        assertTrue("$straight of $rides rides are straight", straight < rides / 100)

        // 500T crosses the Bosphorus on the second bridge, which a straight line misses by far.
        val bridge = Point(41.0912, 29.0613)
        val busiest = (0 until net.patternCount).filter { net.line(it).name == "500T" }
            .maxByOrNull { net.tripsFrom[it + 1] - net.tripsFrom[it] }!!
        val path = net.path(net.stopsFrom[busiest], net.stopsFrom[busiest + 1] - 1)
        val away = path.zipWithNext { a, b ->
            (0..20).minOf { Point(a.lat + (b.lat - a.lat) * it / 20, a.lon + (b.lon - a.lon) * it / 20).metresTo(bridge) }
        }.min()
        assertTrue("500T passes $away m from the bridge", away < 100)
    }

    @Test fun searchWorksWithoutTurkishLetters() {
        assertEquals("500T", net.lines[search.lines("500t").first()].name)
        assertEquals("M11", net.lines[search.lines("m11").first()].name)
        assertEquals("kadikoy", Search.plain(search.places("kadikoy").first().name))
        assertTrue(search.places("uskudar").isNotEmpty())
    }

    /** One box finds everything: a line by its number, a stop and a street by their names. */
    @Test fun oneBoxFindsLinesStopsAndStreets() {
        assertEquals("500T", net.lines[search.lines("500t").first()].name)
        assertTrue(search.places("500t").isEmpty())
        assertTrue(search.places("zincirlikuyu").isNotEmpty())
        val places = Places(File("src/main/assets/places.bin").readBytes())
        assertTrue(places.find("bağdat caddesi").any { it.kind == "Street" })
        assertTrue(places.find("500t").isEmpty())
    }

    @Test fun frontsOfLoopsAreShort() {
        assertEquals("Kirazlıtepe, loop", Search.front("KİRAZLITEPE - ÜSKÜDAR CAMİİ ÖNÜ (Ring)"))
        assertEquals("Üsküdar Camii Önü", Search.front("Üsküdar Camii Önü"))
        val loops = net.patternHeadsign.filter { it.endsWith("(Ring)") }.map(Search::front)
        assertTrue(loops.isNotEmpty() && loops.all { it.length > ", loop".length })
    }

    /** What matters of a real route is neither under the box, nor under the panel, nor under the button. */
    @Test fun aRouteFitsIntoTheFreePartOfTheMap() {
        for ((from, to) in listOf("Kadıköy" to "Taksim", "Üsküdar" to "Zincirlikuyu", "Pendik" to "Bakırköy")) for (j in plan(from, to, 9 * 3600)) {
            val points = j.rides.flatMap { net.path(it.board, it.alight) }
            for (room in listOf(Room(720, 280, 860), Room(720, 200, 1200), Room(1080, 420, 1300))) {
                val tile = if (room.width == 720) 512.0 else 768.0
                val side = room.width / 360.0 * 42
                val corner = room.width / 360.0 * 76
                val c = cameraFor(points, room, tile, side, corner, 8.0, 16.8)
                val scale = worldPixels(tile, c.zoom)
                for (p in points) {
                    val x = (worldX(p) - c.x) * scale + room.width / 2.0
                    val y = (worldY(p) - c.y) * scale + room.middle
                    assertTrue("$from - $to: $x, $y", x in side - 1..room.width - side + 1 && y in room.top + 1.0..room.bottom - 1.0)
                    assertFalse("$from - $to: under the button", x > room.width - corner && y > room.bottom - corner)
                }
            }
        }
    }
}

/** How the panel, the map and the buses on it move. */
class MotionTest {
    private fun run(spring: Spring, frame: Double): Pair<Double, Double> {
        var time = 0.0
        var top = spring.at
        while (!spring.resting && time < 3) {
            spring.step(frame)
            time += frame
            top = maxOf(top, spring.at)
        }
        return time to top
    }

    @Test fun theSpringArrivesSoonAndHardlySwings() {
        for (frame in listOf(1 / 120.0, 1 / 60.0, 1 / 20.0)) {
            val spring = Spring(400.0).apply { target = 1400.0 }
            val (time, top) = run(spring, frame)
            assertEquals(1400.0, spring.at, 0.0)
            assertTrue("$time s", time < 0.7)
            assertTrue("up to $top", top < 1410)
        }
    }

    @Test fun theSpringKeepsTheSpeedOfTheFinger() {
        val slow = Spring(400.0).apply { target = 800.0 }
        val fast = Spring(400.0).apply { target = 800.0; speed = 4000.0 }
        repeat(3) { slow.step(1 / 60.0); fast.step(1 / 60.0) }
        assertTrue(fast.at - slow.at > 80) // 98 without the pull
    }

    @Test fun aQuickSwipeGoesToTheNextHeight() {
        val heights = listOf(400, 800, 1400)
        fun at(at: Int, speed: Int) = restingPlace(heights, at.toDouble(), speed.toDouble(), 700.0)
        assertEquals(1, at(450, 2000))
        assertEquals(2, at(850, 2000))
        assertEquals(2, at(1400, 2000))
        assertEquals(1, at(1300, -2000))
        assertEquals(0, at(700, -2000))
        assertEquals(0, at(400, -2000))
        assertEquals(0, at(550, 0)) // let go without a push: the nearest
        assertEquals(1, at(650, 0))
        assertEquals(1, at(550, 600)) // a gentle push tips the balance
    }

    @Test fun theMapCoastsForAMomentOnly() {
        val coasting = Coasting(3000.0)
        assertEquals(0.0, coasting.gone(0.0), 0.0)
        assertTrue(coasting.speed(0.6) < 40)
        assertEquals(390.0, coasting.gone(2.0), 1.0) // half of what the first version did
    }

    @Test fun aFlightBeginsAndEndsExactlyAndNeverLeapsOnTheWay() {
        val a = Camera(worldX(Point(41.0367, 29.0310)), worldY(Point(41.0367, 29.0310)), 16.8)
        val near = Camera(a.x + 1e-6, a.y, 15.2)
        val far = Camera(worldX(Point(40.8776, 29.2310)), worldY(Point(40.8776, 29.2310)), 16.0)
        for (b in listOf(near, far, Camera(a.x, a.y, 13.0), a)) {
            val flight = Flight(a, b, 720 / 512.0)
            assertTrue(flight.millis in 380..900)
            for ((end, part) in listOf(a to 0.0, b to 1.0, a to 1e-9, b to 1 - 1e-9)) {
                val c = flight.at(part)
                assertEquals(end.zoom, c.zoom, 1e-4)
                assertEquals(end.x, c.x, 1e-8)
                assertEquals(end.y, c.y, 1e-8)
            }
            // On the screen, the picture never moves by more than a small part of its width from one frame to the next.
            val frames = (flight.millis / 16).toInt()
            (0..frames).map { flight.at(easeBoth(it / frames.toDouble())) }.zipWithNext { p, q ->
                val width = 720 / worldPixels(512.0, minOf(p.zoom, q.zoom))
                assertTrue(kotlin.math.hypot(q.x - p.x, q.y - p.y) < width / 4)
            }
        }
        assertTrue("a long way is flown higher up", Flight(a, far, 720 / 512.0).at(0.5).zoom < 14)
        assertTrue(Flight(a, far, 720 / 512.0).millis > Flight(a, near, 720 / 512.0).millis)
    }

    @Test fun aBusGlidesAlongItsRoad() {
        val corner = Trail(listOf(Point(41.0, 29.0), Point(41.0, 29.01), Point(41.01, 29.01)))
        val metre = 1 / 40_075_000.0 / kotlin.math.cos(Math.toRadians(41.0))
        val a = corner.find(worldX(Point(41.0001, 29.005)), worldY(Point(41.0001, 29.005)), 60 * metre)!!
        val b = corner.find(worldX(Point(41.005, 29.0101)), worldY(Point(41.005, 29.0101)), 60 * metre)!!
        assertTrue(a < b)
        corner.at((a + corner.along[1]) / 2) { _, y -> assertEquals(worldY(Point(41.0, 29.0)), y, 1e-9) } // still before the corner
        corner.at(b) { x, y ->
            assertEquals(worldX(Point(41.0, 29.01)), x, 1e-9)
            assertEquals(worldY(Point(41.005, 29.0)), y, 1e-7)
        }
        assertEquals(null, corner.find(worldX(Point(41.02, 29.0)), worldY(Point(41.02, 29.0)), 60 * metre))
        assertEquals(41.005, pointAt(worldX(Point(41.005, 29.0)), worldY(Point(41.005, 29.0))).lat, 1e-9)
    }

    private val home = Point(41.0, 29.0)
    private fun east(metres: Int) = Point(41.0, 29.0 + metres / 83_900.0)
    private fun last(age: Long, metres: Float = 15f, trust: Trust = Trust.OLD) = Found(home, metres, 1_000_000_000 - age, trust)
    private val start = 1_000_000_000L
    private fun check(point: Point, trust: Trust, spot: Found?) {
        assertEquals(point, spot?.point)
        assertEquals(trust, spot?.trust)
    }

    private fun Seek.hear(point: Point, metres: Float, now: Long) = hear(point, metres, at = now, now = now)

    @Test fun anExactPositionIsUsedAtOnce() {
        val seek = Seek(began = 1_000, rough = false)
        check(home, Trust.SURE, seek.hear(home, 20f, 1_200))
        assertTrue(seek.over)
        assertEquals(200L, seek.exactAfter)
        assertEquals(null, seek.hear(Point(41.1, 29.0), 5f, 2_000))
    }

    @Test fun aVeryRoughPositionWaitsForABetterOne() {
        val mast = Point(41.01, 29.0)
        val seek = Seek(began = 0, rough = false)
        assertEquals(null, seek.hear(mast, 900f, 500))
        check(mast, Trust.ROUGH, seek.look(Seek.PATIENCE))
        assertFalse(seek.over)
        assertEquals("said already", null, seek.look(Seek.PATIENCE + 1_000))
        assertEquals("a worse one changes nothing", null, seek.hear(Point(41.05, 29.0), 3_000f, 9_000))
        check(home, Trust.SURE, seek.hear(home, 15f, 20_000))
        assertTrue(seek.over)
    }

    @Test fun aFairlyRoughOneDoesNotWait() {
        val seek = Seek(began = 0, rough = false)
        check(east(200), Trust.ROUGH, seek.hear(east(200), 300f, 900))
        assertEquals(900L, seek.roughAfter)
        assertEquals(null, seek.exactAfter)
        check(east(100), Trust.ROUGH, seek.hear(east(100), 200f, 2_000))
        check(home, Trust.SURE, seek.hear(home, 30f, 9_000))
    }

    @Test fun theLastPlaceIsShownWhileTheNewOneIsLookedFor() {
        val seek = Seek(start, rough = false, last = last(40 * 60_000))
        check(home, Trust.OLD, seek.told)
        assertFalse(seek.over)
        assertEquals("it waits a moment", null, seek.hear(east(500), 900f, start + 1_000))
        val wide = seek.look(start + Seek.PATIENCE)
        check(home, Trust.ROUGH, wide) // better than the middle of a wide circle
        assertEquals("all of it", 1400f, wide!!.metres, 5f)
        val close = seek.hear(east(150), 250f, start + 6_000)
        check(home, Trust.ROUGH, close)
        assertEquals(400f, close!!.metres, 5f)
        assertEquals("a wider one changes nothing", null, seek.hear(east(500), 900f, start + 40_000))
        assertFalse(seek.over)
        check(east(20), Trust.SURE, seek.hear(east(20), 12f, start + 45_000))
        assertTrue(seek.over)
    }

    @Test fun aRoughPositionConfirmsOnlyAPlaceFromAMomentAgo() {
        val recent = Seek(start, rough = false, last = last(5 * 60_000))
        check(home, Trust.SURE, recent.hear(east(150), 250f, start + 500))
        assertFalse("but it may be more exact", recent.over)
        val old = Seek(start, rough = false, last = last(45 * 60_000))
        check(home, Trust.ROUGH, old.hear(east(150), 250f, start + 500))
    }

    @Test fun theLastExactPlaceCountsAlsoIfARoughOneCameAfterIt() {
        val exact = last(45 * 60_000)
        val fits = Seek(start, rough = false, last = Found(east(300), 400f, start - 120_000, Trust.OLD), exact = exact)
        check(home, Trust.OLD, fits.told)
        assertEquals("45 minutes, not 2", exact.at, fits.told!!.at)
        check(home, Trust.ROUGH, fits.hear(east(300), 450f, start + 500))
        check(east(4_000), Trust.ROUGH, fits.hear(east(4_000), 300f, start + 1_000))
        check(east(500), Trust.ROUGH, fits.hear(east(500), 280f, start + 2_000)) // it was wrong once

        val gone = Seek(start, rough = false, last = Found(east(3_000), 400f, start - 120_000, Trust.OLD), exact = exact)
        check(east(3_000), Trust.OLD, gone.told)
        assertTrue(Seek.exact(listOf(last(1_000, 400f), exact, last(50 * 60_000))) === exact)
    }

    @Test fun whoHasTravelledIsNotShownWhereTheyWere() {
        val seek = Seek(start, rough = false, last = last(40 * 60_000))
        check(east(5_000), Trust.ROUGH, seek.hear(east(5_000), 400f, start + 1_000))
    }

    @Test fun aPlaceFromAMomentAgoIsEnough() {
        assertTrue(Seek(start, rough = false, last = last(30_000)).over)
        assertFalse("not if it was rough", Seek(start, rough = false, last = last(30_000, 400f)).over)
        val walking = Seek(start, rough = false, last = last(120_000, trust = Trust.SURE))
        check(home, Trust.SURE, walking.told)
        assertFalse(walking.over)
        assertEquals("a mast is no reason to jump", null, walking.hear(east(450), 300f, start + 500))
        check(Trust.OLD, Seek(start, rough = false, last = last(240_000, trust = Trust.SURE)))
        assertEquals("of no use any more", null, Seek(start, rough = false, last = last(Seek.OLDEST + 1)).told)
    }

    private fun check(trust: Trust, seek: Seek) = assertEquals(trust, seek.told?.trust)

    @Test fun theSearchGoesOnUntilThePlaceIsExact() {
        val cold = Seek(began = 0, rough = false)
        assertEquals(null, cold.look(600_000))
        check(home, Trust.ROUGH, cold.hear(home, 400f, 600_000))
        assertFalse("GPS may need minutes", cold.over)
        check(east(30), Trust.SURE, cold.hear(east(30), 20f, 640_000))
        assertTrue(cold.over)
        assertEquals(600_000L, cold.roughAfter)
        assertEquals(640_000L, cold.exactAfter)
    }

    @Test fun aPositionFromLongAgoIsNotNews() {
        val seek = Seek(start, rough = false)
        assertEquals(null, seek.hear(home, 10f, at = start - 61_000, now = start + 100))
        assertEquals(null, seek.roughAfter)
        check(home, Trust.SURE, seek.hear(home, 10f, at = start - 5_000, now = start + 200))
        assertEquals("what counts is how long someone waits", 200L, seek.exactAfter)
    }

    @Test fun anOldPositionGivesWayToANewOne() {
        val seek = Seek(began = 0, rough = false)
        check(home, Trust.ROUGH, seek.hear(home, 150f, 1_000))
        assertEquals("less exact", null, seek.hear(east(2_000), 400f, 10_000))
        check(east(2_000), Trust.ROUGH, seek.hear(east(2_000), 400f, 32_000))
    }

    @Test fun aPlaceGrowsOldWhileNothingIsHeard() {
        val seek = Seek(start, rough = false, last = last(120_000, trust = Trust.SURE))
        assertEquals(null, seek.look(start + 50_000))
        check(home, Trust.OLD, seek.look(start + 61_000))
        assertEquals("said already", null, seek.look(start + 80_000))

        val rough = Seek(began = 0, rough = false)
        check(home, Trust.ROUGH, rough.hear(home, 250f, 1_000))
        check(home, Trust.OLD, rough.look(200_000)) // and it does not confirm itself
        assertEquals(null, rough.look(210_000))

        val heard = Seek(start, rough = false, last = last(120_000, trust = Trust.SURE))
        for (s in 10L..300 step 10) assertEquals(null, heard.hear(east(100), 250f, start + s * 1_000))
        check(Trust.SURE, heard) // it was confirmed all the time
    }

    @Test fun aPlaceThatWasRefutedIsNotUsedAgain() {
        val seek = Seek(start, rough = false, last = last(10_000, trust = Trust.SURE), doubt = true)
        assertFalse(seek.over)
        check(Trust.OLD, seek)
        check(east(5_000), Trust.ROUGH, seek.hear(east(5_000), 400f, start + 100))
    }

    @Test fun anExactPlaceFromAMomentAgoIsBetterThanARoughOneFromNow() {
        val exact = last(20_000)
        val mast = last(2_000, 400f)
        assertTrue(Seek.newest(listOf(mast, exact), start) === exact)
        assertTrue("it is older now", Seek.newest(listOf(mast, last(90_000)), start) === mast)
        val wide = last(1_000, 2_000f)
        assertTrue(Seek.newest(listOf(wide, mast), start) === mast)
        assertTrue(Seek.newest(listOf(wide), start) === wide)
        assertEquals(null, Seek.newest(emptyList(), start))
    }

    @Test fun theDotGoesAlongWithThePhone() {
        val known = Found(home, 10f, 0, Trust.SURE)
        check(east(40), Trust.SURE, known.next(east(40), 12f, 5_000, rough = false))
        val still = known.next(east(15), 30f, 5_000, rough = false)
        check(home, Trust.SURE, still)
        assertEquals("but it was confirmed", 5_000L, still?.at)
        assertEquals("too rough", null, known.next(east(40), 300f, 5_000, rough = false))
        assertEquals("from before", null, known.next(east(40), 5f, -1, rough = false))
        check(east(3_000), Trust.SURE, known.next(east(3_000), 2_000f, 5_000, rough = true))

        assertTrue(known.refutedBy(east(3_000), 1_000f, 5_000))
        assertFalse("it can be a little outside", known.refutedBy(east(1_500), 1_000f, 5_000))
        assertFalse("from before", known.refutedBy(east(3_000), 1_000f, -1))
    }

    @Test fun theLastSearchesAreKept() {
        var text = Tried.add("", Tried(1, null, null, "", false))
        assertEquals(listOf(null, null), Tried.read(text).single().let { listOf(it.first, it.exact) })
        for (i in 2L..12) text = Tried.add(text, Tried(i, 900, 12_300, "gps", true))
        val all = Tried.read(text)
        assertEquals((12L downTo 3).toList(), all.map { it.began })
        assertEquals("12 900 12300 gps true", all[0].toString())
        assertEquals(emptyList<Tried>(), Tried.read("what is this"))

        // Looking again and again without an end is one search.
        var metro = Tried.add("", Tried(0, 900, 5_000, "gps", true))
        for (m in 1L..5) metro = Tried.add(metro, Tried(m * 60_000, null, null, "", true))
        assertEquals(listOf(300_000L, 0L), Tried.read(metro).map { it.began })
        metro = Tried.add(metro, Tried(400_000, null, 7_000, "gps", true))
        assertEquals(3, Tried.read(metro).size)
        metro = Tried.add(Tried.add(metro, Tried(500_000, null, null, "", true)), Tried(5_000_000, null, null, "", true))
        assertEquals(5, Tried.read(metro).size)
    }

    @Test fun whoAllowsOnlyTheRoughPositionDoesNotWait() {
        check(home, Trust.SURE, Seek(began = 0, rough = true).hear(home, 2_000f, 100))
    }
}
