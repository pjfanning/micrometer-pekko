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

import java.util.concurrent.ConcurrentLinkedQueue

import scala.collection.JavaConverters._

import org.aspectj.bridge.{IMessage, IMessageHandler}

/**
 * Collects the errors the AspectJ weaver reports while loading classes, which it otherwise only logs before
 * loading the class unwoven. Installed for the tests by `src/test/resources/META-INF/aop.xml`. Errors are
 * still printed, as they would be without it.
 */
class RecordingWeaverMessageHandler extends IMessageHandler {
  RecordingWeaverMessageHandler.installed = true

  override def handleMessage(message: IMessage): Boolean = {
    if (message.isError || message.isAbort || message.isFailed) {
      RecordingWeaverMessageHandler.errors.add(message.toString)
      System.err.println(s"[weaver] $message")
    }
    false
  }

  // the info and weaveinfo messages are many and of no interest here
  override def isIgnoring(kind: IMessage.Kind): Boolean =
    !IMessage.ERROR.isSameOrLessThan(kind)

  override def dontIgnore(kind: IMessage.Kind): Unit = ()
  override def ignore(kind: IMessage.Kind): Unit = ()
}

object RecordingWeaverMessageHandler {
  private val errors = new ConcurrentLinkedQueue[String]()

  /** Whether the weaver has created a handler, so that an empty list of errors means something. */
  @volatile var installed = false

  def recordedErrors: Seq[String] = errors.asScala.toList
}
