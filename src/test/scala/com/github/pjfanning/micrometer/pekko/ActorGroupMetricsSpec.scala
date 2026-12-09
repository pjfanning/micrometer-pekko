/*
 * =========================================================================================
 * Copyright © 2017,2018 Workday, Inc.
 * Copyright © 2013-2017 the kamon project <http://kamon.io/>
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language governing permissions
 * and limitations under the License.
 * =========================================================================================
 */
package com.github.pjfanning.micrometer.pekko

import org.apache.pekko.actor._
import org.apache.pekko.routing.RoundRobinPool
import org.apache.pekko.testkit.TestProbe

import java.util.concurrent.CountDownLatch

import scala.concurrent.duration.DurationInt

class ActorGroupMetricsSpec extends TestKitBaseSpec("ActorGroupMetricsSpec") with ActorGroupMetricsBehaviours {

  import ActorGroupMetrics._

  "the actor group metrics" should {
    behave like actorGroupMetrics(ActorFlavour.Classic)

    "respect the configured include and exclude filters for routee actors" in {
      val trackedRouter = createTestPoolRouter("tracked-router")
      val nonTrackedRouter = createTestPoolRouter("non-tracked-router")
      val excludedTrackedRouter = createTestPoolRouter("tracked-explicitly-excluded-router")

      findGroupRecorder("tracked") should not be empty
      findGroupRecorder("exclusive") shouldBe empty
      val map = findGroupRecorder("tracked")
      map.getOrElse(ActorCountMetricName, -1.0) shouldEqual 5.0
      map.getOrElse(MessageCountMetricName, -1.0) shouldEqual 1.0

      system.stop(trackedRouter)
      eventually(timeout(5.seconds)) {
        findGroupRecorder("tracked").getOrElse(ActorCountMetricName, -1.0) shouldEqual 0.0
      }

      val trackedRouter2 = createTestPoolRouter("tracked-router2")
      val trackedRouter3 = createTestPoolRouter("tracked-router3")

      val map2 = findGroupRecorder("tracked")
      map.getOrElse(MessageCountMetricName, -1.0) shouldEqual 1.0
      //map.getOrElse(MailboxMetricName, -1.0) shouldEqual 0.0

      map2.getOrElse(ActorCountMetricName, -1.0) shouldEqual 10.0
      map2.getOrElse(MessageCountMetricName, -1.0) shouldEqual 3.0
    }
  }

  "the actor group metrics of a child actor" should {
    // A top level actor is started asynchronously, so the messages sent to it straight after it is created
    // may reach it through its UnstartedCell. A child is not, and these go straight to its mailbox.
    //
    // Asserted on a group that only this child belongs to. The gauges of a group are shared, and the
    // routees of the preceding test are still running: one of them replies before its own handling of the
    // message is counted back out, so that count can land after beforeEach has cleared the registry and
    // leave the "tracked" gauge at -1 for the whole of this test.
    "take the messages a stopped actor never handled back out of the mailbox size" in {
      val gate = new CountDownLatch(1)
      val reply = TestProbe()
      system.actorOf(Props(new StoppingChildParent(gate, 3, reply.ref)), "tracked-stopping-parent")
      val child = reply.expectMsgType[ActorRef](10.seconds)
      reply.watch(child)

      try {
        eventually(timeout(5.seconds)) {
          findGroupRecorder("stopping-child").getOrElse(MailboxMetricName, -1.0) shouldEqual 3.0
        }
      } finally {
        gate.countDown()
      }
      reply.expectTerminated(child, 10.seconds)

      eventually(timeout(5.seconds)) {
        findGroupRecorder("stopping-child").getOrElse(MailboxMetricName, -1.0) shouldEqual 0.0
      }
    }
  }

  def createTestPoolRouter(routerName: String): ActorRef = {
    val router = system.actorOf(RoundRobinPool(5).props(Props[RouterMetricsTestActor]()), routerName)
    val initialiseListener = TestProbe()

    // Ensure that the router has been created before returning.
    import RouterMetricsTestActor._
    router.tell(Ping, initialiseListener.ref)
    initialiseListener.expectMsg(Pong)

    router
  }

}

/**
 * Creates a StoppingOnFirstMessageActor as its child, queues the messages up behind it and reports it.
 */
class StoppingChildParent(gate: CountDownLatch, messages: Int, reportTo: ActorRef) extends Actor {
  private val child = context.actorOf(Props(new StoppingOnFirstMessageActor(gate)), "child")
  (1 to messages).foreach(_ => child ! ActorMetricsTestActor.Discard)
  reportTo ! child

  override def receive: Receive = Actor.emptyBehavior
}
