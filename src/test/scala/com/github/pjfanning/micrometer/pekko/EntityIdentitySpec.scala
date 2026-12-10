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

import io.micrometer.core.instrument.{Meter, Tag}
import org.apache.pekko.actor._
import org.apache.pekko.routing.{RoundRobinGroup, RoundRobinPool}
import org.apache.pekko.testkit.TestProbe
import org.scalatest.concurrent.Eventually

/**
 * How the per actor and per router metrics identify the actor or router. The style is fixed for the life
 * of the JVM, so each test asserts whichever one the tests were started with: `name` for `sbt test` and
 * `tags` for `sbt testIdentifiedByTags`.
 */
class EntityIdentitySpec extends TestKitBaseSpec("EntityIdentitySpec") with Eventually {

  import RouterMetricsTestActor._

  private val DefaultDispatcher = "pekko.actor.default-dispatcher"
  private val byTags = MetricsConfig.identifyByTags

  "the identity style" should {
    "be tags only when the configuration asks for it" in {
      byTags shouldBe sys.props.get("config.resource").contains("application-tags.conf")
    }
  }

  "the actor metrics" should {
    "identify the actor in the configured style" in {
      val actor = system.actorOf(Props[RouterMetricsTestActor]().withDispatcher("tracked-fjp"), "tracked-Identity-actor")
      ping(actor)

      val named = metersNamed("pekko_actor_message_count_entityidentityspec_user_tracked_identity_actor")
      val tagged = metersNamed("pekko_actor_message_count").filter(hasPath("EntityIdentitySpec/user/tracked-Identity-actor"))

      if (byTags) {
        named shouldBe empty
        tagged.map(tagsOf) shouldEqual Seq(Map(
          "path" -> "EntityIdentitySpec/user/tracked-Identity-actor",
          "system" -> "EntityIdentitySpec",
          "dispatcher" -> "tracked-fjp",
          "class" -> classOf[RouterMetricsTestActor].getName))
      } else {
        named.map(tagsOf) shouldEqual Seq(Map.empty)
        tagged shouldBe empty
      }
    }

    "identify the mailbox number of messages gauge in the same way as the other metrics" in {
      val actor = system.actorOf(Props[RouterMetricsTestActor](), "tracked-identity-mailbox")
      ping(actor)

      val named = metersNamed("pekko_actor_mailbox_number_of_messages_entityidentityspec_user_tracked_identity_mailbox")
      val tagged = metersNamed("pekko_actor_mailbox_number_of_messages")
        .filter(hasPath("EntityIdentitySpec/user/tracked-identity-mailbox"))

      if (byTags) {
        named shouldBe empty
        tagged.map(tagsOf) shouldEqual metersNamed("pekko_actor_message_count")
          .filter(hasPath("EntityIdentitySpec/user/tracked-identity-mailbox")).map(tagsOf)
        tagged should have size 1
      } else {
        named.map(tagsOf) shouldEqual Seq(Map.empty)
        tagged shouldBe empty
      }
    }

    // The meters of the first actor are left in place for this, so that both can be seen side by side.
    "give an actor of another class its own tagged metrics when it takes over a path" in {
      val removeOnStop = MetricsConfig.removeOnStop
      MetricsConfig.setRemoveOnStop(false)
      try takeOverAPath() finally MetricsConfig.setRemoveOnStop(removeOnStop)
    }
  }

  "the router metrics" should {
    // The router and its routees share one set of metrics. The routees run on another dispatcher than the
    // router here, and it is the router that everything is tagged with.
    "identify the router in the configured style, for the router and its routees alike" in {
      val router = system.actorOf(
        RoundRobinPool(2).props(Props[RouterMetricsTestActor]().withDispatcher("tracked-fjp")),
        "tracked-Identity-router")
      ping(router)

      val metricNames = Seq("pekko_router_routing_time", "pekko_router_processing_time",
        "pekko_router_message_count", "pekko_router_routee_count", "pekko_router_mailbox_size")

      metricNames.foreach { metricName =>
        val named = metersNamed(s"${metricName}_entityidentityspec_user_tracked_identity_router")
        val tagged = metersNamed(metricName).filter(hasPath("EntityIdentitySpec/user/tracked-Identity-router"))

        withClue(metricName) {
          if (byTags) {
            named shouldBe empty
            tagged.map(tagsOf) shouldEqual Seq(Map(
              "path" -> "EntityIdentitySpec/user/tracked-Identity-router",
              "system" -> "EntityIdentitySpec",
              "dispatcher" -> DefaultDispatcher,
              "routerClass" -> classOf[RoundRobinPool].getName,
              "routeeClass" -> classOf[RouterMetricsTestActor].getName))
          } else {
            named.map(tagsOf) shouldEqual Seq(Map.empty)
            tagged shouldBe empty
          }
        }
      }
    }
  }

  "the router metrics of a group" should {
    // a group routes to actors that it did not create, so it cannot say what class they are
    "not claim to know the class of the routees" in {
      val routee = system.actorOf(Props[RouterMetricsTestActor](), "identity-group-routee")
      val router = system.actorOf(RoundRobinGroup(List(routee.path.toStringWithoutAddress)).props(),
        "tracked-identity-group")
      ping(router)

      val named = metersNamed("pekko_router_routing_time_entityidentityspec_user_tracked_identity_group")
      val tagged = metersNamed("pekko_router_routing_time")
        .filter(hasPath("EntityIdentitySpec/user/tracked-identity-group"))

      if (byTags) {
        named shouldBe empty
        tagged.map(tagsOf) shouldEqual Seq(Map(
          "path" -> "EntityIdentitySpec/user/tracked-identity-group",
          "system" -> "EntityIdentitySpec",
          "dispatcher" -> DefaultDispatcher,
          "routerClass" -> classOf[RoundRobinGroup].getName,
          "routeeClass" -> "unknown"))
      } else {
        named.map(tagsOf) shouldEqual Seq(Map.empty)
        tagged shouldBe empty
      }
    }
  }

  private def takeOverAPath(): Unit = {
    val first = system.actorOf(Props[RouterMetricsTestActor](), "tracked-identity-replaced")
    ping(first)
    val watcher = TestProbe()
    watcher.watch(first)
    system.stop(first)
    watcher.expectTerminated(first)

    // the watcher can be told that the actor has terminated just before its parent frees the name
    val second = eventually(timeout(5.seconds)) {
      system.actorOf(Props[OtherIdentityActor](), "tracked-identity-replaced")
    }
    ping(second)
    ping(second)

    val named = metersNamed("pekko_actor_message_count_entityidentityspec_user_tracked_identity_replaced")
    val tagged = metersNamed("pekko_actor_message_count")
      .filter(hasPath("EntityIdentitySpec/user/tracked-identity-replaced"))

    if (byTags) {
      named shouldBe empty
      tagged.map(m => tagsOf(m)("class") -> valueOf(m)).toMap shouldEqual Map(
        classOf[RouterMetricsTestActor].getName -> 1.0,
        classOf[OtherIdentityActor].getName -> 2.0)
    } else {
      named.map(valueOf) shouldEqual Seq(3.0)
      tagged shouldBe empty
    }
  }

  private def ping(ref: ActorRef): Unit = {
    val probe = TestProbe()
    ref.tell(Ping, probe.ref)
    probe.expectMsg(5.seconds, Pong)
  }

  private def metersNamed(name: String): Seq[Meter] =
    PekkoMetricRegistry.getRegistry.find(name).meters().asScala.toSeq

  private def tagsOf(meter: Meter): Map[String, String] =
    meter.getId.getTags.asScala.map((tag: Tag) => tag.getKey -> tag.getValue).toMap

  private def hasPath(path: String)(meter: Meter): Boolean = tagsOf(meter).get("path").contains(path)

  private def valueOf(meter: Meter): Double = meter.measure().asScala.head.getValue
}

class OtherIdentityActor extends Actor {
  import RouterMetricsTestActor._
  override def receive: Receive = {
    case Ping => sender() ! Pong
  }
}
