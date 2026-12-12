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

import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

import org.apache.pekko.actor.{ActorRef, ActorSystem, Address}
import org.apache.pekko.cluster.{Cluster, MemberStatus, TestMembers}
import org.apache.pekko.cluster.ClusterEvent._
import org.apache.pekko.testkit.TestProbe
import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.Eventually

class ClusterMetricsSpec extends BaseSpec with Eventually {

  private val SystemName = "ClusterMetricsSpec"

  // A one node cluster that joins itself. Enough to exercise the subscription, the snapshot handling and
  // every gauge, without the flakiness of standing up a second node in CI.
  private val config = ConfigFactory.parseString(
    """
      |pekko.actor.provider = "cluster"
      |pekko.remote.artery.canonical.hostname = "127.0.0.1"
      |pekko.remote.artery.canonical.port = 0
      |pekko.cluster.jmx.enabled = off
      |pekko.coordinated-shutdown.terminate-actor-system = on
      |""".stripMargin).withFallback(ConfigFactory.load())

  private var system: ActorSystem = _
  private var listener: ActorRef = _

  // a member that only the listener is told about
  private val other = Address("pekko", SystemName, "10.0.0.1", 7355)
  private val otherName = other.toString

  override def beforeAll(): Unit = {
    super.beforeAll()
    system = ActorSystem(SystemName, config)
  }

  override def afterAll(): Unit = {
    if (system != null) Await.result(system.terminate(), 30.seconds)
    super.afterAll()
  }

  "the cluster metrics" should {
    "report the members of a cluster this node has joined" in {
      val cluster = Cluster(system)
      listener = ClusterMetrics.monitor(system)
      cluster.join(cluster.selfAddress)

      // Becoming Up and becoming leader are separate cluster events, so both are waited on. Asserting
      // leadership after only the member count had settled failed on CI, where LeaderChanged had not
      // arrived yet.
      eventually(timeout(30.seconds), interval(200.millis)) {
        ClusterMetrics.memberCount(SystemName, "up").get should be (1L)
        ClusterMetrics.isLeader(SystemName).get should be (1L)
      }

      ClusterMetrics.unreachableMemberCount(SystemName).get should be (0L)

      // the statuses nobody is in are reported at zero rather than left unregistered
      ClusterMetrics.memberCount(SystemName, "down").get should be (0L)
      ClusterMetrics.memberCount(SystemName, "leaving").get should be (0L)

      // and the gauges really are in the registry, not just in the holders
      gaugeValue(ClusterMetrics.MemberCountMetricName, "up") should be (1.0)
    }

    "report the status and reachability of each member, and the unreachable data centres" in {
      val self = Cluster(system).selfAddress.toString
      memberGauge(ClusterMetrics.MemberStatusMetricName, self, Some("up")) should be (1.0)
      memberGauge(ClusterMetrics.MemberReachableMetricName, self) should be (1.0)
      ClusterMetrics.unreachableDataCenterCount(SystemName).get should be (0L)
      gauge(ClusterMetrics.UnreachableDataCenterCountMetricName) should be (0.0)
    }

    "follow a member through reachability and status changes, and remove its gauges when it is removed" in {
      listener ! MemberUp(TestMembers.up(other))
      eventually(timeout(5.seconds)) {
        memberGauge(ClusterMetrics.MemberStatusMetricName, otherName, Some("up")) should be (1.0)
        memberGauge(ClusterMetrics.MemberReachableMetricName, otherName) should be (1.0)
      }

      listener ! UnreachableMember(TestMembers.up(other))
      eventually(timeout(5.seconds)) {
        memberGauge(ClusterMetrics.MemberReachableMetricName, otherName) should be (0.0)
        ClusterMetrics.unreachableMemberCount(SystemName).get should be (1L)
      }

      listener ! ReachableMember(TestMembers.up(other))
      eventually(timeout(5.seconds)) {
        memberGauge(ClusterMetrics.MemberReachableMetricName, otherName) should be (1.0)
      }

      // only the gauge for the status the member is in now is left
      listener ! MemberLeft(TestMembers.leaving(other))
      eventually(timeout(5.seconds)) {
        memberGauge(ClusterMetrics.MemberStatusMetricName, otherName, Some("leaving")) should be (1.0)
        memberGauge(ClusterMetrics.MemberStatusMetricName, otherName, Some("up")) should be (-1.0)
      }

      listener ! MemberRemoved(TestMembers.removed(other), MemberStatus.Leaving)
      eventually(timeout(5.seconds)) {
        memberGauge(ClusterMetrics.MemberStatusMetricName, otherName, Some("leaving")) should be (-1.0)
        memberGauge(ClusterMetrics.MemberReachableMetricName, otherName) should be (-1.0)
      }
      memberGauge(ClusterMetrics.MemberReachableMetricName, Cluster(system).selfAddress.toString) should be (1.0)
    }

    "count the unreachable data centres" in {
      listener ! UnreachableDataCenter("dc2")
      listener ! UnreachableDataCenter("dc3")
      eventually(timeout(5.seconds)) {
        ClusterMetrics.unreachableDataCenterCount(SystemName).get should be (2L)
      }

      listener ! ReachableDataCenter("dc2")
      eventually(timeout(5.seconds)) {
        ClusterMetrics.unreachableDataCenterCount(SystemName).get should be (1L)
      }
    }

    "remove the per member gauges when it stops monitoring" in {
      val self = Cluster(system).selfAddress.toString
      val probe = TestProbe()(system)
      probe.watch(listener)
      system.stop(listener)
      probe.expectTerminated(listener, 10.seconds)

      memberGauge(ClusterMetrics.MemberStatusMetricName, self, Some("up")) should be (-1.0)
      memberGauge(ClusterMetrics.MemberReachableMetricName, self) should be (-1.0)
    }
  }

  private def gauge(name: String): Double = {
    val gauge = PekkoMetricRegistry.getRegistry.find(name).tag(ClusterMetrics.ActorSystem, SystemName).gauge()
    if (gauge == null) -1.0 else gauge.value()
  }

  private def memberGauge(name: String, member: String, status: Option[String] = None): Double = {
    val search = PekkoMetricRegistry.getRegistry.find(name)
      .tag(ClusterMetrics.ActorSystem, SystemName)
      .tag(ClusterMetrics.MemberTag, member)
    val gauge = status.fold(search)(search.tag(ClusterMetrics.Status, _)).gauge()
    if (gauge == null) -1.0 else gauge.value()
  }

  private def gaugeValue(name: String, status: String): Double = {
    val gauge = PekkoMetricRegistry.getRegistry.find(name)
      .tag(ClusterMetrics.ActorSystem, SystemName)
      .tag(ClusterMetrics.Status, status)
      .gauge()
    if (gauge == null) -1.0 else gauge.value()
  }
}
