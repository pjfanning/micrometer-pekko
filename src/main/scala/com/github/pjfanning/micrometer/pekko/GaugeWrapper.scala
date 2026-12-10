package com.github.pjfanning.micrometer.pekko

import java.util.concurrent.atomic.DoubleAdder

import scala.collection.JavaConverters._

import com.github.pjfanning.micrometer.pekko.impl.DoubleFunction
import io.micrometer.core.instrument.{Gauge, MeterRegistry, Tag}

case class GaugeWrapper(registry: MeterRegistry, name: String, tags: Iterable[Tag]) {
  private val adder = new DoubleAdder
  private val fn = new DoubleFunction[DoubleAdder](_.doubleValue)
  // the registry holds the adder weakly, as MeterRegistry.gauge does
  private val gauge = Gauge.builder(name, adder, fn).tags(tags.asJava).register(registry)
  def decrement(): Unit = increment(-1.0)
  def increment(): Unit = increment(1.0)
  def increment(d: Double): Unit = adder.add(d)
  /** The current value, which can still be read once the gauge has been removed from the registry. */
  def value: Double = adder.doubleValue
  private[pekko] def remove(): Unit = registry.remove(gauge)
}
