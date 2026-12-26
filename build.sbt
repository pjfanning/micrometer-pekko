import sbtghactions.JavaSpec.Distribution.Temurin

organization := "com.github.pjfanning"

name := "micrometer-pekko"

ThisBuild / scalaVersion := "2.13.18"

// pekko 2.0.0 is not published for Scala 2.12
ThisBuild / crossScalaVersions := Seq("2.13.18", "3.3.9")

// pekko 2.0.0 ships Java 17 bytecode, so the old -target:jvm-1.8 cannot be honoured. -release also
// checks the code against the Java 17 platform API rather than only setting the bytecode version, and
// unlike -target it is understood by both Scala 2 and Scala 3 (Scala 3 ignored -target:jvm-1.8 with a
// warning).
scalacOptions ++= Seq("-release", "17")

val scalaReleaseVersion = SettingKey[Int]("scalaReleaseVersion")
scalaReleaseVersion := {
  val v = scalaVersion.value
  CrossVersion.partialVersion(v).map(_._1.toInt).getOrElse {
    throw new RuntimeException(s"could not get Scala release version from $v")
  }
}

def sysPropOrDefault(propName: String, default: String): String = Option(System.getProperty(propName)) match {
  case Some(propVal) if !propVal.trim.isEmpty => propVal.trim
  case _ => default
}

val pekkoVersion = "2.1.0"
val aspectjweaverVersion = "1.9.27"
val micrometerVersion = "1.18.1"

update / checksums := Nil

libraryDependencies ++= Seq(
  "org.slf4j" % "slf4j-api" % "2.0.20",
  "io.micrometer" % "micrometer-core" % micrometerVersion,
  "org.apache.pekko" %% "pekko-actor" % pekkoVersion,
  "org.apache.pekko" %% "pekko-slf4j" % pekkoVersion,
  "com.typesafe" % "config" % "1.4.10",
  "org.aspectj" % "aspectjweaver" % aspectjweaverVersion,
  // Only needed by ClusterMetrics, which nothing else references, so users without a cluster never load it
  "org.apache.pekko" %% "pekko-cluster" % pekkoVersion % Provided,
  // Only needed by the remote message instrumentation, which is inactive without it
  "org.apache.pekko" %% "pekko-remote" % pekkoVersion % Provided,
  // Only needed by the persistence instrumentation, which is inert unless a PersistentActor exists
  "org.apache.pekko" %% "pekko-persistence" % pekkoVersion % Provided,
  // Only needed by the typed supervision and stash instrumentation, which is inactive without it
  "org.apache.pekko" %% "pekko-actor-typed" % pekkoVersion % Provided,
  // pekko-actor-typed is on the test classpath, and a cluster provider swaps its local receptionist for
  // the cluster one, which lives here
  "org.apache.pekko" %% "pekko-cluster-typed" % pekkoVersion % Test,
  // to check that the cluster modules, which are woven like the rest of pekko, weave without errors
  "org.apache.pekko" %% "pekko-cluster-sharding-typed" % pekkoVersion % Test,
  "org.apache.pekko" %% "pekko-testkit" % pekkoVersion % Test,
  "org.scalatest" %% "scalatest" % "3.2.20" % Test,
  "ch.qos.logback" % "logback-classic" % "1.6.10" % Test
)

Compile / unmanagedSourceDirectories ++= {
  if (scalaReleaseVersion.value > 2) {
    Seq(
      (LocalRootProject / baseDirectory).value / "src" / "main" / "scala-3"
    )
  } else {
    Seq(
      (LocalRootProject / baseDirectory).value / "src" / "main" / "scala-2"
    )
  }
}

enablePlugins(JavaAgent)
javaAgents += "org.aspectj" % "aspectjweaver" % aspectjweaverVersion % Test

Test / testOptions += Tests.Argument(TestFrameworks.ScalaTest, "-oD")

Test / parallelExecution := false
logBuffered := false

Test / javaOptions += s"""-Dconfig.resource=${sysPropOrDefault("config.resource", "application.conf")}"""

// The per actor and per router metrics are named in one of two styles, chosen by configuration that is
// read once per JVM, so the tests are run a second time for the style that is not the default.
addCommandAlias("testIdentifiedByTags",
  """; set Test / javaOptions += "-Dconfig.resource=application-tags.conf"; test""")

// pekko 2.0.0's artery pulls agrona 2.x, whose UnsafeApi reads jdk.internal.misc.Unsafe rather than
// sun.misc.Unsafe. JDK 17 does not export that package to the unnamed module, so remoting fails to
// initialise with an IllegalAccessError before this flag. pekko 1.7.0 pulls agrona 1.x and needs nothing.
Test / javaOptions += "--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED"

publishMavenStyle := true

Test / publishArtifact := false

pomIncludeRepository := { _ => false }

homepage := Some(url("https://github.com/pjfanning/micrometer-pekko"))

licenses := Seq("The Apache Software License, Version 2.0" -> url("https://www.apache.org/licenses/LICENSE-2.0.txt"))

pomExtra := (
  <developers>
    <developer>
      <id>pjfanning</id>
      <name>PJ Fanning</name>
      <url>https://github.com/pjfanning</url>
    </developer>
    <developer>
      <id>ivantopo</id>
      <name>Ivan Topolnjak</name>
      <url>https://twitter.com/ivantopo</url>
    </developer>
    <developer>
      <id>dpsoft</id>
      <name>Diego Parra</name>
      <url>https://twitter.com/diegolparra</url>
    </developer>
  </developers>
)

// pekko 2.0.0 requires Java 17, so the Java 8 job cannot run against it
ThisBuild / githubWorkflowJavaVersions := Seq(JavaSpec(Temurin, "17"))
ThisBuild / githubWorkflowTargetTags ++= Seq("v*")
ThisBuild / githubWorkflowPublishTargetBranches := Seq(
  RefPredicate.Equals(Ref.Branch("main")),
  RefPredicate.Equals(Ref.Branch("1.0.x")),
  RefPredicate.StartsWith(Ref.Tag("v"))
)

ThisBuild / githubWorkflowBuild := Seq(
  WorkflowStep.Sbt(List("test"), name = Some("Build project")),
  WorkflowStep.Sbt(List("testIdentifiedByTags"),
    name = Some("Test with actors and routers identified by tags"))
)

ThisBuild / githubWorkflowPublish := Seq(
  WorkflowStep.Sbt(
    List("ci-release"),
    env = Map(
      "PGP_PASSPHRASE" -> "${{ secrets.PGP_PASSPHRASE }}",
      "PGP_SECRET" -> "${{ secrets.PGP_SECRET }}",
      "SONATYPE_PASSWORD" -> "${{ secrets.SONATYPE_PASSWORD }}",
      "SONATYPE_USERNAME" -> "${{ secrets.SONATYPE_USERNAME }}",
      "CI_SNAPSHOT_RELEASE" -> "+publishSigned"
    )
  )
)
