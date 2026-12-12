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
package org.apache.pekko.monitor.instrumentation

import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

import com.github.pjfanning.micrometer.pekko.{MetricsConfig, RemoteMetrics}
import org.apache.pekko.actor.{ActorRef, ExtendedActorSystem}
import org.apache.pekko.remote.artery.RemoteInstrument
import org.aspectj.lang.ProceedingJoinPoint
import org.aspectj.lang.annotation.{Around, Aspect, Pointcut}

/**
 * Adds a [[MetricsRemoteInstrument]] to the remote instruments of every Artery transport, so that it does
 * not have to be listed in `pekko.remote.artery.advanced.instruments`.
 *
 * `RemoteInstruments.create` is pekko's `@InternalStableApi` for exactly this: OpenTelemetry's agent
 * appends its own instrument there too. It is called once for each encoder and decoder, and each is
 * given its own instrument.
 */
@Aspect
class RemoteInstrumentsInstrumentation {

  @Pointcut("execution(* org.apache.pekko.remote.artery.RemoteInstruments$.create(..)) && args(system, *)")
  def createRemoteInstruments(system: ExtendedActorSystem): Unit = {}

  @Around("createRemoteInstruments(system)")
  def aroundCreateRemoteInstruments(pjp: ProceedingJoinPoint, system: ExtendedActorSystem): AnyRef = {
    val instruments = pjp.proceed()
    if (MetricsConfig.remoteEnabled) {
      instruments match {
        case vector: Vector[RemoteInstrument @unchecked] => vector :+ new MetricsRemoteInstrument(system.name)
        case other                                       => other
      }
    } else {
      instruments
    }
  }
}

/**
 * Records the size of each remote message and the time taken to serialize or deserialize it. It writes
 * and reads no metadata of its own.
 */
class MetricsRemoteInstrument(systemName: String) extends RemoteInstrument {
  import RemoteMetrics._

  // looked up once: this is called for every remote message
  private val outboundSize = messageSize(systemName, Outbound)
  private val inboundSize = messageSize(systemName, Inbound)
  private val outboundTime = serializationTime(systemName, Outbound).timer
  private val inboundTime = serializationTime(systemName, Inbound).timer

  override def identifier: Byte = MetricsConfig.remoteInstrumentIdentifier

  override def serializationTimingEnabled: Boolean = true

  override def remoteWriteMetadata(recipient: ActorRef, message: Object, sender: ActorRef, buffer: ByteBuffer): Unit = ()

  override def remoteMessageSent(recipient: ActorRef, message: Object, sender: ActorRef, size: Int, time: Long): Unit = {
    outboundSize.record(size.toDouble)
    outboundTime.record(time, TimeUnit.NANOSECONDS)
  }

  override def remoteReadMetadata(recipient: ActorRef, message: Object, sender: ActorRef, buffer: ByteBuffer): Unit = ()

  override def remoteMessageReceived(recipient: ActorRef, message: Object, sender: ActorRef, size: Int, time: Long): Unit = {
    inboundSize.record(size.toDouble)
    inboundTime.record(time, TimeUnit.NANOSECONDS)
  }
}
