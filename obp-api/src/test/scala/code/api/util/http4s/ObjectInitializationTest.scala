/**
Open Bank Project - API
Copyright (C) 2011-2026, TESOBE GmbH.

This program is free software: you can redistribute it and/or modify
it under the terms of the GNU Affero General Public License as published by
the Free Software Foundation, either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU Affero General Public License for more details.

You should have received a copy of the GNU Affero General Public License
along with this program.  If not, see <http://www.gnu.org/licenses/>.

Email: contact@tesobe.com
TESOBE GmbH.
Osloer Strasse 16/17
Berlin 13359, Germany

This product includes software developed at
TESOBE (http://www.tesobe.com/)

  */

package code.api.util.http4s

import cats.effect.IO
import cats.effect.unsafe.IORuntime
import org.scalatest.featurespec.AnyFeatureSpec
import org.scalatest.matchers.should.Matchers

import java.util.concurrent.{CountDownLatch, TimeUnit}

/**
 * The objects that hold request keys and fiber locals are first touched by the first requests a
 * freshly started instance serves. Threads that lose the race wait on the JVM's class
 * initialisation lock, so when those threads are the IO runtime's compute threads, an initialiser
 * that needs a compute thread of its own never finishes and no request is answered again.
 */
class ObjectInitializationTest extends AnyFeatureSpec with Matchers {

  private val objects = List(
    "code.api.util.http4s.Http4sRequestAttributes$",
    "code.api.util.http4s.RequestScopeConnection$",
    "code.api.dynamic.entity.Http4sDynamicEntity$",
    "code.api.dynamic.domainapi.DomainApiPaths$"
  )

  /** Defines its own copy of one object, so that its initialiser runs again. */
  private class FreshCopy(objectClassName: String) extends ClassLoader(getClass.getClassLoader) {
    private val prefix = objectClassName.stripSuffix("$")

    override def loadClass(name: String, resolve: Boolean): Class[_] =
      if (name == prefix || name.startsWith(prefix + "$")) {
        Option(findLoadedClass(name)).getOrElse {
          val in = getParent.getResourceAsStream(name.replace('.', '/') + ".class")
          if (in == null) throw new ClassNotFoundException(name)
          val bytes = try in.readAllBytes() finally in.close()
          defineClass(name, bytes, 0, bytes.length)
        }
      } else super.loadClass(name, resolve)

    def initialise(): Unit = { Class.forName(objectClassName, true, this); () }
  }

  /**
   * Blocks the compute threads one by one until a further task cannot start, which leaves none free.
   * One at a time, because a task queued behind a blocked thread would not reach an idle one.
   */
  private def withBusyComputeThreads[A](body: => A): A = {
    val release = new CountDownLatch(1)
    def startsOneMoreBlocker(): Boolean = {
      val started = new CountDownLatch(1)
      IO { started.countDown(); release.await() }.unsafeRunAndForget()(IORuntime.global)
      started.await(2, TimeUnit.SECONDS)
    }
    val limit = 4 * Runtime.getRuntime.availableProcessors()
    try {
      Iterator.continually(startsOneMoreBlocker()).take(limit).exists(started => !started) shouldBe true
      body
    } finally release.countDown()
  }

  Feature("Initialising request-scoped objects does not depend on a free compute thread") {
    objects.foreach { objectClassName =>
      Scenario(s"${objectClassName.stripSuffix("$")} initialises while every compute thread is busy") {
        val initialised = new CountDownLatch(1)
        withBusyComputeThreads {
          val initialiser = new Thread(() => { new FreshCopy(objectClassName).initialise(); initialised.countDown() })
          initialiser.setDaemon(true)
          initialiser.start()
          initialised.await(10, TimeUnit.SECONDS) shouldBe true
        }
      }
    }
  }
}
