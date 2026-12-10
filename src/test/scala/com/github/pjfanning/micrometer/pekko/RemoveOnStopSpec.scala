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

import scala.collection.JavaConverters._
import scala.concurrent.duration.DurationInt

import io.micrometer.core.instrument.{ImmutableTag, Tag}
import org.apache.pekko.actor._
import org.apache.pekko.monitor.instrumentation.CellInfo
import org.apache.pekko.routing.RoundRobinPool
import org.apache.pekko.testkit.TestProbe
import org.scalatest.concurrent.Eventually

/**
 * `micrometer.pekko.metric.remove-on-stop`. The setting is on in the test configuration, as it is by
 * default. It is read once, so each test sets what it needs and the configured value is put back afterwards.
 */
class RemoveOnStopSpec extends TestKitBaseSpec("RemoveOnStopSpec") with Eventually {

  import RouterMetricsTestActor._

  private val configured = MetricsConfig.removeOnStop

  override def afterAll(): Unit = {
    MetricsConfig.setRemoveOnStop(configured)
    super.afterAll()
  }

  "remove-on-stop" should {
    "be on by default" in {
      configured shouldBe true
    }
  }

  "the meters of an actor" should {
    "stay registered when it stops, if the setting is off" in {
      MetricsConfig.setRemoveOnStop(false)
      val actor = createActor("tracked-kept-actor")
      val metrics = actorMetricsOf(actor)

      // the meters would be removed as the actor is told to stop, which is before it has terminated
      stop(actor)

      registered(metrics) should contain only true
      ActorMetrics.hasMetricsFor(entityOf(actor, MetricsConfig.Actor)) shouldBe true
    }

    "be removed when it stops, leaving the actor group's meters" in {
      MetricsConfig.setRemoveOnStop(true)
      val actor = createActor("tracked-removed-actor")
      val metrics = actorMetricsOf(actor)
      registered(metrics) should contain only true
      registered(metrics.mailboxNumberOfMessagesName, metrics.tags) shouldBe true

      stop(actor)

      eventually(timeout(5.seconds)) {
        registered(metrics) should contain only false
        registered(metrics.mailboxNumberOfMessagesName, metrics.tags) shouldBe false
        ActorMetrics.hasMetricsFor(entityOf(actor, MetricsConfig.Actor)) shouldBe false
      }
      registered(ActorGroupMetrics.ActorCountMetricName, groupTags("tracked")) shouldBe true
    }

    "start from zero for the next actor at the same path" in {
      MetricsConfig.setRemoveOnStop(true)
      val first = createActor("tracked-recreated-actor")
      val firstMetrics = actorMetricsOf(first)
      firstMetrics.messages.count() shouldEqual 1.0

      stop(first)
      eventually(timeout(5.seconds)) {
        ActorMetrics.hasMetricsFor(entityOf(first, MetricsConfig.Actor)) shouldBe false
      }

      val second = eventually(timeout(5.seconds)) {
        createActor("tracked-recreated-actor")
      }
      ping(second)
      val secondMetrics = actorMetricsOf(second)

      secondMetrics should not be theSameInstanceAs(firstMetrics)
      registered(secondMetrics) should contain only true
      counterValue(secondMetrics.messages.getId.getName, secondMetrics.tags) shouldEqual 2.0
    }

    // a restart keeps the cell, so the actor has not stopped
    "be kept when it restarts" in {
      MetricsConfig.setRemoveOnStop(true)
      val actor = createActor("tracked-restarted-actor")
      val metrics = actorMetricsOf(actor)

      actor ! Fail
      eventually(timeout(5.seconds)) {
        metrics.restarts.count() shouldEqual 1.0
      }
      ping(actor)

      actorMetricsOf(actor) should be theSameInstanceAs metrics
      registered(metrics) should contain only true
      counterValue(metrics.messages.getId.getName, metrics.tags) shouldEqual 3.0
    }
  }

  "the meters of a router" should {
    "be removed when it stops" in {
      MetricsConfig.setRemoveOnStop(true)
      val router = system.actorOf(RoundRobinPool(2).props(Props[RouterMetricsTestActor]()), "tracked-removed-router")
      ping(router)
      val entity = entityOf(router, MetricsConfig.Router)
      val metrics = RouterMetrics.metricsFor(entity).get
      registered(metrics) should contain only true

      stop(router)

      eventually(timeout(5.seconds)) {
        registered(metrics) should contain only false
        RouterMetrics.hasMetricsFor(entity) shouldBe false
      }
    }

    // only the router itself stopping removes them: its routees share them and come and go
    "be kept when one of its routees stops" in {
      MetricsConfig.setRemoveOnStop(true)
      val router = system.actorOf(RoundRobinPool(2).props(Props[RouterMetricsTestActor]()), "tracked-kept-router")
      ping(router)
      val entity = entityOf(router, MetricsConfig.Router)
      val metrics = RouterMetrics.metricsFor(entity).get

      val probe = TestProbe()
      system.actorSelection(router.path / "*").tell(Identify(1), probe.ref)
      val routee = probe.expectMsgType[ActorIdentity].ref.get
      probe.expectMsgType[ActorIdentity]
      stop(routee)

      eventually(timeout(5.seconds)) {
        MeterLookup.gaugeValue(metrics.routeeCount) shouldEqual Some(1.0)
      }
      registered(metrics) should contain only true
      RouterMetrics.metricsFor(entity).get should be theSameInstanceAs metrics
    }
  }

  private def createActor(name: String): ActorRef = {
    val actor = system.actorOf(Props[RouterMetricsTestActor](), name)
    ping(actor)
    actor
  }

  private def ping(ref: ActorRef): Unit = {
    val probe = TestProbe()
    ref.tell(Ping, probe.ref)
    probe.expectMsg(5.seconds, Pong)
  }

  private def stop(ref: ActorRef): Unit = {
    val watcher = TestProbe()
    watcher.watch(ref)
    system.stop(ref)
    watcher.expectTerminated(ref, 10.seconds)
  }

  private def entityOf(ref: ActorRef, category: String): Entity = Entity(CellInfo.cellName(system, ref), category)

  private def actorMetricsOf(ref: ActorRef): ActorMetrics = {
    val entity = entityOf(ref, MetricsConfig.Actor)
    ActorMetrics.hasMetricsFor(entity) shouldBe true
    ActorMetrics.metricsFor(entity).get
  }

  private def registered(metrics: ActorMetrics): Seq[Boolean] = {
    val names = Seq(metrics.mailboxSize.name, metrics.stashSize.name) ++
      Seq(metrics.processingTime.timer, metrics.timeInMailbox.timer, metrics.messages, metrics.errors,
        metrics.restarts, metrics.systemMessages).map(_.getId.getName)
    names should have size 8
    names.map(registered(_, metrics.tags))
  }

  private def registered(metrics: RouterMetrics): Seq[Boolean] = {
    val names = Seq(metrics.mailboxSize.name, metrics.routeeCount.name, metrics.stashSize.name) ++
      Seq(metrics.routingTime.timer, metrics.processingTime.timer, metrics.timeInMailbox.timer, metrics.messages,
        metrics.errors, metrics.restarts, metrics.systemMessages).map(_.getId.getName)
    names should have size 10
    names.map(registered(_, metrics.tags))
  }

  private def registered(name: String, tags: Iterable[Tag]): Boolean =
    !PekkoMetricRegistry.getRegistry.find(name).tags(tags.asJava).meters().isEmpty

  private def counterValue(name: String, tags: Iterable[Tag]): Double =
    PekkoMetricRegistry.getRegistry.find(name).tags(tags.asJava).counter().count()

  private def groupTags(group: String): Iterable[Tag] = Seq(new ImmutableTag(ActorGroupMetrics.GroupName, group))
}
