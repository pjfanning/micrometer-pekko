/*
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 */
package com.github.pjfanning.micrometer.pekko

import java.util.concurrent.CountDownLatch

import scala.concurrent.duration.DurationInt

import org.apache.pekko.actor._
import org.apache.pekko.monitor.instrumentation.CellInfo
import org.apache.pekko.routing.{BalancingPool, Pool, RoundRobinPool}
import org.scalatest.concurrent.Eventually

class RouterMailboxSizeSpec extends TestKitBaseSpec("RouterMailboxSizeSpec") with Eventually {

  private val PoolSize = 2
  private val Messages = 6

  "the router mailbox size" should {
    "count the messages waiting on and being handled by the routees, until they have been handled" in {
      val gate = new CountDownLatch(1)
      val router = createGatedRouter(RoundRobinPool(PoolSize), "tracked-mailbox-pool-router", gate)

      try {
        (1 to Messages).foreach(_ => router ! "work")
        eventually(timeout(5.seconds)) {
          mailboxSizeOf(router) shouldEqual Messages.toDouble
        }
      } finally {
        gate.countDown()
      }

      eventually(timeout(5.seconds)) {
        mailboxSizeOf(router) shouldEqual 0.0
      }
    }

    // The routees of a balancing pool share one mailbox, so the routee that handles a message need not be
    // the one it was sent to.
    "follow the shared mailbox of a balancing pool" in {
      val gate = new CountDownLatch(1)
      val router = createGatedRouter(BalancingPool(PoolSize), "tracked-mailbox-balancing-router", gate)

      try {
        (1 to Messages).foreach(_ => router ! "work")
        eventually(timeout(5.seconds)) {
          mailboxSizeOf(router) shouldEqual Messages.toDouble
        }
      } finally {
        gate.countDown()
      }

      eventually(timeout(5.seconds)) {
        mailboxSizeOf(router) shouldEqual 0.0
      }
    }

    // The gauge outlives the router and is picked up again by the next router at the same path, so what
    // its routees never handled must not be left in it. Each routee stops on the first message it is
    // given, which leaves the rest of what it was sent unhandled.
    "take the messages that stopped routees never handled back out" in {
      val gate = new CountDownLatch(1)
      val router = system.actorOf(
        RoundRobinPool(PoolSize).props(Props(new GatedRoutee(gate, stopOnFirstMessage = true))),
        "tracked-mailbox-stopping-router")

      val metrics = try {
        (1 to Messages).foreach(_ => router ! "work")
        eventually(timeout(5.seconds)) {
          mailboxSizeOf(router) shouldEqual Messages.toDouble
        }
        metricsOf(router)
      } finally {
        gate.countDown()
      }

      // a routee's share is taken out as it stops, which is before the one message it did handle is timed
      eventually(timeout(5.seconds)) {
        MeterLookup.gaugeValue(metrics.mailboxSize) shouldEqual Some(0.0)
        metrics.timeInMailbox.timer.count() shouldEqual PoolSize.toLong
      }
    }
  }

  private def createGatedRouter(pool: Pool, name: String, gate: CountDownLatch): ActorRef =
    system.actorOf(pool.props(Props(new GatedRoutee(gate))), name)

  private def mailboxSizeOf(router: ActorRef): Double =
    MeterLookup.gaugeValue(metricsOf(router).mailboxSize).getOrElse(-1.0)

  private def metricsOf(router: ActorRef): RouterMetrics = {
    val entity = Entity(CellInfo.cellName(system, router), MetricsConfig.Router)
    RouterMetrics.hasMetricsFor(entity) shouldBe true
    RouterMetrics.metricsFor(entity).get
  }
}

/** Holds every message it is given until the gate opens, and can then stop rather than go on to the next. */
class GatedRoutee(gate: CountDownLatch, stopOnFirstMessage: Boolean = false) extends Actor {
  override def receive: Receive = {
    case _ =>
      gate.await()
      if (stopOnFirstMessage) context.stop(self)
  }
}
