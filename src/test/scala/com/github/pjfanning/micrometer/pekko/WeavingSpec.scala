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

import java.io.File
import java.util.jar.JarFile

import scala.collection.JavaConverters._
import scala.concurrent.Await
import scala.concurrent.duration.DurationInt

import org.apache.pekko.actor.{Actor, ActorSystem, Props}
import org.apache.pekko.cluster.Cluster
import org.apache.pekko.cluster.ddata.DistributedData
import org.apache.pekko.cluster.sharding.{ClusterSharding, ClusterShardingSettings, ShardRegion}
import org.apache.pekko.cluster.singleton.ClusterSingletonManager
import org.apache.pekko.serialization.SerializationExtension
import org.apache.pekko.testkit.TestProbe
import com.typesafe.config.ConfigFactory

/**
 * The pekko cluster modules are woven like the rest of pekko. They used to be excluded, because of
 * [[https://github.com/kontainers/micrometer-akka/issues/84 issue 84]], an AspectJ 1.9.6 bug that made the
 * weaver fail on `DDataShardCoordinator`. The weaver does not fail the class load when it cannot weave a
 * class, it reports the error and loads the class unwoven, so the errors it reports are collected by
 * RecordingWeaverMessageHandler and checked here.
 */
class WeavingSpec extends BaseSpec {

  // one class from each cluster module, to find its jar by
  private val clusterModules = Seq(
    classOf[Cluster],
    classOf[ClusterSharding],
    classOf[ClusterSingletonManager],
    classOf[DistributedData],
    classOf[org.apache.pekko.cluster.typed.Cluster],
    classOf[org.apache.pekko.cluster.sharding.typed.scaladsl.ClusterSharding])

  "the weaver" should {
    "weave every class of the pekko cluster modules without errors" in {
      val loader = getClass.getClassLoader
      val classNames = clusterModules.flatMap(classesInJarOf).distinct
      classNames.size should be > 1000

      val loaded = classNames.count { name =>
        try {
          Class.forName(name, false, loader)
          true
        } catch {
          // a class that needs an optional dependency which is not on the test classpath, eg. lmdbjava for
          // the durable distributed data store
          case _: LinkageError | _: ClassNotFoundException => false
        }
      }
      loaded should be > (classNames.size * 9 / 10)

      RecordingWeaverMessageHandler.installed shouldBe true
      RecordingWeaverMessageHandler.recordedErrors shouldBe empty
    }

    "leave cluster sharding working" in {
      val config = ConfigFactory.parseString(
        """
          |pekko.actor.provider = "cluster"
          |pekko.remote.artery.canonical.hostname = "127.0.0.1"
          |pekko.remote.artery.canonical.port = 0
          |pekko.cluster.jmx.enabled = off
          |pekko.coordinated-shutdown.terminate-actor-system = on
          |""".stripMargin).withFallback(ConfigFactory.load())
      val system = ActorSystem("WeavingSpec", config)
      try {
        val cluster = Cluster(system)
        cluster.join(cluster.selfAddress)

        val extractEntityId: ShardRegion.ExtractEntityId = { case message @ EchoEntity.Echo(id, _) => (id, message) }
        val extractShardId: ShardRegion.ExtractShardId = {
          case EchoEntity.Echo(id, _)        => (math.abs(id.hashCode) % 10).toString
          case ShardRegion.StartEntity(id) => (math.abs(id.hashCode) % 10).toString
        }
        val region = ClusterSharding(system).start("echo", Props[EchoEntity](), ClusterShardingSettings(system),
          extractEntityId, extractShardId)

        val probe = TestProbe()(system)
        (1 to 20).foreach { i =>
          region.tell(EchoEntity.Echo(s"entity-$i", i), probe.ref)
          probe.expectMsg(30.seconds, i)
        }

        // a serializer inside org.apache.pekko.cluster, which is only measured now that it is woven
        val serializer = SerializationExtension(system).findSerializerFor(ShardRegion.StartEntity("entity-1"))
        serializer.getClass.getName should startWith("org.apache.pekko.cluster.sharding.")
        serializer.toBinary(ShardRegion.StartEntity("entity-1"))
        SerializationMetrics.time(serializer.getClass.getSimpleName, SerializationMetrics.Serialize).timer.count() should be >= 1L
      } finally {
        Await.result(system.terminate(), 30.seconds)
      }

      RecordingWeaverMessageHandler.recordedErrors shouldBe empty
    }
  }

  private def classesInJarOf(cls: Class[_]): Seq[String] = {
    val jar = new JarFile(new File(cls.getProtectionDomain.getCodeSource.getLocation.toURI))
    try {
      jar.entries().asScala.map(_.getName)
        .filter(name => name.endsWith(".class") && name.startsWith("org/apache/pekko/cluster/"))
        .map(_.stripSuffix(".class").replace('/', '.'))
        .toList
    } finally {
      jar.close()
    }
  }
}

class EchoEntity extends Actor {
  override def receive: Receive = {
    case EchoEntity.Echo(_, value) => sender() ! value
  }
}

object EchoEntity {
  final case class Echo(id: String, value: Int)
}
