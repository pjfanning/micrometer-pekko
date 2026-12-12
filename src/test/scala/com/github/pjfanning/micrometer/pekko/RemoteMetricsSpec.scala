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

import org.apache.pekko.actor.{Actor, ActorIdentity, ActorRef, ActorSystem, Identify, Props, RootActorPath}
import org.apache.pekko.actor.ExtendedActorSystem
import org.apache.pekko.testkit.TestProbe
import com.typesafe.config.ConfigFactory
import org.scalatest.concurrent.Eventually

class RemoteMetricsSpec extends BaseSpec with Eventually {

  private val SenderName = "RemoteMetricsSpecSender"
  private val ReceiverName = "RemoteMetricsSpecReceiver"

  private val config = ConfigFactory.parseString(
    """
      |pekko.actor.provider = "remote"
      |pekko.remote.artery.canonical.hostname = "127.0.0.1"
      |pekko.remote.artery.canonical.port = 0
      |pekko.actor.allow-java-serialization = on
      |pekko.actor.warn-about-java-serializer-usage = off
      |""".stripMargin).withFallback(ConfigFactory.load())

  private var sender: ActorSystem = _
  private var receiver: ActorSystem = _

  override def beforeAll(): Unit = {
    super.beforeAll()
    sender = ActorSystem(SenderName, config)
    receiver = ActorSystem(ReceiverName, config)
  }

  override def afterAll(): Unit = {
    Seq(sender, receiver).filter(_ != null).foreach(system => Await.result(system.terminate(), 30.seconds))
    super.afterAll()
  }

  "the remote metrics" should {
    "measure the messages sent and received over Artery, whatever serialized them" in {
      receiver.actorOf(Props[RemoteEchoActor](), "echo")
      val receiverAddress = receiver.asInstanceOf[ExtendedActorSystem].provider.getDefaultAddress
      val probe = TestProbe()(sender)

      sender.actorSelection(RootActorPath(receiverAddress) / "user" / "echo").tell(Identify("echo"), probe.ref)
      val echo = probe.expectMsgType[ActorIdentity](30.seconds).ref.getOrElse(fail("echo actor not found"))
      // a message of the test's own, serialized by java serialization, which no pekko serializer handles
      val payload = RemoteTestMessage("x" * 1000)
      echo.tell(payload, probe.ref)
      probe.expectMsg(30.seconds, payload)

      eventually(timeout(10.seconds)) {
        // the message and its echo, plus the Identify, the handshake and any other system traffic
        val sentSize = RemoteMetrics.messageSize(SenderName, RemoteMetrics.Outbound)
        sentSize.count() should be >= 2L
        sentSize.max() should be > 1000.0
        val receivedSize = RemoteMetrics.messageSize(SenderName, RemoteMetrics.Inbound)
        receivedSize.count() should be >= 2L
        receivedSize.max() should be > 1000.0

        RemoteMetrics.messageSize(ReceiverName, RemoteMetrics.Inbound).max() should be > 1000.0
        RemoteMetrics.messageSize(ReceiverName, RemoteMetrics.Outbound).max() should be > 1000.0

        RemoteMetrics.serializationTime(SenderName, RemoteMetrics.Outbound).timer.count() should be >= 2L
        RemoteMetrics.serializationTime(ReceiverName, RemoteMetrics.Inbound).timer.count() should be >= 2L
      }
    }
  }
}

final case class RemoteTestMessage(text: String)

class RemoteEchoActor extends Actor {
  override def receive: Receive = {
    case message => sender() ! message
  }
}
