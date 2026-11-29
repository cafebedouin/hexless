// hexless: the JVM side. Everything that makes or reads bytes runs on the reference implementation, sigma-state,
// at the version below; the Scala compiler is on the classpath for its ToolBox (`hexless build` compiles the
// caller's code at run time), and ASM for `hexless map`, which reads sigma-state's bytecode.
//
//   sbt --batch compile writeClasspath    # bin/hexless runs this itself on first use and after a source change
//
// Another sigma-state version:
//   sbt -Dhexless.sigma=6.0.6 ...                 (the map then needs that tag's source too)
//   HEXLESS_SIGMA_VERSION=6.0.6 sbt ...           (same, as an env var for the release and launcher wrappers)
// Locally-published checkout: HEXLESS_SIGMA_SRC=/path/to/checkout bin/hexless ...   (see scripts/local-sigma.sh)

val sigmaVersion = sys.props.get("hexless.sigma")
  .orElse(sys.env.get("HEXLESS_SIGMA_VERSION"))
  .getOrElse("6.0.7")

ThisBuild / scalaVersion := "2.12.20"
ThisBuild / organization := "io.github.mwaddip"

lazy val writeClasspath = taskKey[File]("Writes the runtime classpath to target/hexless-classpath.txt (read by bin/hexless)")

lazy val hexless = (project in file("."))
  .settings(
    name := "hexless",
    libraryDependencies ++= Seq(
      "org.scorexfoundation" %% "sigma-state" % sigmaVersion,
      "org.scala-lang" % "scala-compiler" % scalaVersion.value,
      "org.ow2.asm" % "asm" % "9.6",
      "org.ow2.asm" % "asm-tree" % "9.6",
      "org.ow2.asm" % "asm-analysis" % "9.6",
      "org.scalameta" %% "munit" % "0.7.29" % Test
    ),
    testFrameworks += new TestFramework("munit.Framework"),
    Compile / mainClass := Some("sigma.hexless.Main"),
    writeClasspath := {
      val cp  = (Runtime / fullClasspath).value.files.map(_.getAbsolutePath).mkString(java.io.File.pathSeparator)
      val out = target.value / "hexless-classpath.txt"
      IO.write(out, cp + "\n" + sigmaVersion + "\n")
      out
    }
  )

// `sbt assembly` writes target/hexless-scala.jar: the JVM-only extra (the Scala ToolBox cannot run in the native image),
// run as `java -cp hexless-scala.jar sigma.hexless.ScalaMain` or through bin/hexless-scala.
hexless / assembly / mainClass := Some("sigma.hexless.ScalaMain")
hexless / assembly / assemblyJarName := "hexless-scala.jar"
hexless / assembly / assemblyOutputPath := target.value / "hexless-scala.jar"
hexless / assembly / assemblyMergeStrategy := {
  case PathList("META-INF", "services", _*)                          => MergeStrategy.concat
  case PathList("META-INF", xs @ _*) if xs.lastOption.exists(n =>
        n.endsWith(".SF") || n.endsWith(".DSA") || n.endsWith(".RSA")) => MergeStrategy.discard
  case PathList("META-INF", "versions", _*)                           => MergeStrategy.first
  case "module-info.class"                                            => MergeStrategy.discard
  case PathList("META-INF", _*)                                       => MergeStrategy.first
  case x if x.endsWith("reference.conf")                              => MergeStrategy.concat
  case _                                                              => MergeStrategy.first
}
