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

import scala.concurrent.duration.DurationInt

/**
 * Auto-grouping, for the actors under `/user/auto-*` that the test configuration lets into auto groups.
 */
class AutoGroupMetricsSpec extends TestKitBaseSpec("AutoGroupMetricsSpec") with ActorGroupMetricsBehaviours {

  import ActorGroupMetrics._
  import AutoGroupMetricsSpec._

  private val SystemName = "AutoGroupMetricsSpec"

  override def beforeAll(): Unit = {
    super.beforeAll()
    MetricsConfig.setAutoGroupingEnabled(true)
  }

  override def afterAll(): Unit = {
    MetricsConfig.setAutoGroupingEnabled(false)
    super.afterAll()
  }

  "auto-grouping" should {
    "put a top level actor in a group named after it" in {
      ActorFlavour.Classic.create(system, "auto-top")

      val metrics = findGroupRecorder(s"$SystemName/auto-top")
      metrics.getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0
      metrics.getOrElse(MessageCountMetricName, -1.0) shouldEqual 1.0
    }

    "put a typed top level actor in a group named after it" in {
      ActorFlavour.Typed.create(system, "auto-typed")

      val metrics = findGroupRecorder(s"$SystemName/auto-typed")
      metrics.getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0
      metrics.getOrElse(MessageCountMetricName, -1.0) shouldEqual 1.0
    }

    "put the children of one class in one group named by class, whatever they are called" in {
      val parent = createParent("auto-parent")
      val probe = TestProbe()
      parent.tell(CreateChild(Props[AutoGroupWorker](), Some("named-worker")), probe.ref)
      probe.expectMsgType[ActorRef]
      (1 to 3).foreach { _ =>
        parent.tell(CreateChild(Props[AutoGroupWorker](), None), probe.ref)
        probe.expectMsgType[ActorRef]
      }
      parent.tell(CreateChild(Props[AutoGroupOtherWorker](), None), probe.ref)
      probe.expectMsgType[ActorRef]

      eventually(timeout(5.seconds)) {
        findGroupRecorder(s"$SystemName/auto-parent/AutoGroupWorker")
          .getOrElse(ActorCountMetricName, -1.0) shouldEqual 4.0
        findGroupRecorder(s"$SystemName/auto-parent/AutoGroupOtherWorker")
          .getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0
      }
      findGroupRecorder(s"$SystemName/auto-parent").getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0
      findGroupRecorder(s"$SystemName/auto-parent/named-worker") shouldBe empty
    }

    "name each level below the top one by class" in {
      val parent = createParent("auto-tree")
      val probe = TestProbe()
      parent.tell(CreateChild(Props[AutoGroupParent](), Some("middle")), probe.ref)
      val middle = probe.expectMsgType[ActorRef]
      middle.tell(CreateChild(Props[AutoGroupWorker](), Some("leaf")), probe.ref)
      val leaf = probe.expectMsgType[ActorRef]
      leaf.tell(AutoGroupWorker.Ping, probe.ref)
      probe.expectMsg(AutoGroupWorker.Pong)

      val metrics = findGroupRecorder(s"$SystemName/auto-tree/AutoGroupParent/AutoGroupWorker")
      metrics.getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0
      metrics.getOrElse(MessageCountMetricName, -1.0) shouldEqual 1.0
    }

    "count a stopped actor out of its group" in {
      val actor = ActorFlavour.Classic.create(system, "auto-stopping")
      findGroupRecorder(s"$SystemName/auto-stopping").getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0

      system.stop(actor)
      eventually(timeout(5.seconds)) {
        findGroupRecorder(s"$SystemName/auto-stopping").getOrElse(ActorCountMetricName, -1.0) shouldEqual 0.0
      }
    }

    "leave out an actor that the auto group filter excludes" in {
      val parent = createParent("auto-excluding")
      val probe = TestProbe()
      parent.tell(CreateChild(Props[AutoGroupWorker](), Some("excluded-from-auto-group")), probe.ref)
      val child = probe.expectMsgType[ActorRef]
      child.tell(AutoGroupWorker.Ping, probe.ref)
      probe.expectMsg(AutoGroupWorker.Pong)

      findGroupRecorder(s"$SystemName/auto-excluding/AutoGroupWorker") shouldBe empty
    }

    "leave out an actor that is in a configured group" in {
      ActorFlavour.Classic.create(system, "auto-configured")

      findGroupRecorder("auto-configured").getOrElse(ActorCountMetricName, -1.0) shouldEqual 1.0
      findGroupRecorder(s"$SystemName/auto-configured") shouldBe empty
    }

    "leave out routers and their routees" in {
      val router = system.actorOf(RoundRobinPool(3).props(Props[RouterMetricsTestActor]()), "auto-router")
      val probe = TestProbe()
      router.tell(RouterMetricsTestActor.Ping, probe.ref)
      probe.expectMsg(RouterMetricsTestActor.Pong)

      findGroupRecorder(s"$SystemName/auto-router") shouldBe empty
      findGroupRecorder(s"$SystemName/auto-router/RouterMetricsTestActor") shouldBe empty
    }

    "leave out actors created while it is disabled" in {
      MetricsConfig.setAutoGroupingEnabled(false)
      try {
        ActorFlavour.Classic.create(system, "auto-disabled")
      } finally {
        MetricsConfig.setAutoGroupingEnabled(true)
      }

      findGroupRecorder(s"$SystemName/auto-disabled") shouldBe empty
    }
  }

  private def createParent(name: String): ActorRef = {
    val parent = system.actorOf(Props[AutoGroupParent](), name)
    val probe = TestProbe()
    parent.tell(AutoGroupWorker.Ping, probe.ref)
    probe.expectMsg(AutoGroupWorker.Pong)
    parent
  }
}

object AutoGroupMetricsSpec {
  final case class CreateChild(props: Props, name: Option[String])
}

/** Creates the children it is asked for and replies with each one. */
class AutoGroupParent extends Actor {
  import AutoGroupMetricsSpec.CreateChild

  override def receive: Receive = {
    case CreateChild(props, name) =>
      sender() ! name.fold(context.actorOf(props))(context.actorOf(props, _))
    case AutoGroupWorker.Ping => sender() ! AutoGroupWorker.Pong
  }
}

class AutoGroupWorker extends Actor {
  override def receive: Receive = {
    case AutoGroupWorker.Ping => sender() ! AutoGroupWorker.Pong
  }
}

object AutoGroupWorker {
  case object Ping
  case object Pong
}

class AutoGroupOtherWorker extends AutoGroupWorker
