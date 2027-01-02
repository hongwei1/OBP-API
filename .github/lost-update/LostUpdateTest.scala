package code.consumer

import code.api.util.APIUtil
import code.setup.ServerSetup

import java.sql.Connection
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}

/** Sign-ins of a registered application while an administrator changes it. Prints LOST lines; compiled by both builds. */
class LostUpdateTest extends ServerSetup {

  private def connection(autoCommit: Boolean): Connection = {
    val c = APIUtil.vendor.HikariDatasource.ds.getConnection
    c.setAutoCommit(autoCommit)
    c
  }

  private def change(c: Connection, key: String, active: Boolean, secret: String): Unit = {
    val s = c.prepareStatement("UPDATE consumer SET isactive = ?, secret = ? WHERE key_c = ?")
    s.setBoolean(1, active); s.setString(2, secret); s.setString(3, key)
    assert(s.executeUpdate() == 1); s.close()
  }

  private def stored(c: Connection, key: String): (Boolean, String) = {
    val s = c.prepareStatement("SELECT isactive, secret FROM consumer WHERE key_c = ?")
    s.setString(1, key); val r = s.executeQuery(); r.next()
    val found = (r.getBoolean(1), r.getString(2)); s.close(); found
  }

  private def signIn(key: String): Boolean = Consumers.consumers.vend.getOrCreateConsumer(None, None, None, Some("aud"),
    Some(key), Some("https://idp.example.com"), Some("sub-" + key), Some(true), Some("app"), None, None, None, None, None, None, None).isDefined

  private def register(): String = {
    val key = APIUtil.generateUUID()
    assert(Consumers.consumers.vend.getOrCreateConsumer(None, Some(key), Some("first"), None, Some(APIUtil.generateUUID()), None,
      Some(APIUtil.generateUUID()), Some(true), Some("app" + key.take(8)), None, None, None, None, None, None, None).isDefined)
    key
  }

  Feature("An administrator changes an application while it signs in") {

    Scenario("one sign-in reads the application before the change is committed") {
      val key = register()
      val admin = connection(autoCommit = false)
      change(admin, key, active = false, "rotated")
      @volatile var signedIn = ""
      val t = new Thread(() => signedIn = try signIn(key).toString catch { case e: Throwable => e.toString })
      t.start(); Thread.sleep(600); admin.commit(); t.join(20000)
      println(s"LOST|one sign-in|sign-in $signedIn|stored now ${stored(admin, key)}|expected (false,rotated)")
      admin.close()
    }

    Scenario("steady sign-ins, 40 changes") {
      val key = register()
      val stop = new AtomicBoolean(false); val done = new AtomicInteger(0); val failed = new AtomicInteger(0)
      val threads = List.fill(4)(new Thread(() => while (!stop.get) {
        try { signIn(key); done.incrementAndGet() } catch { case _: Throwable => failed.incrementAndGet() }
        Thread.sleep(10)
      }))
      val admin = connection(autoCommit = true)
      threads.foreach(_.start()); Thread.sleep(1000)
      val lost = (1 to 40).count { i =>
        change(admin, key, active = false, s"rotated-$i"); Thread.sleep(150)
        val reverted = stored(admin, key) != ((false, s"rotated-$i"))
        change(admin, key, active = true, s"back-$i"); Thread.sleep(50)
        reverted
      }
      stop.set(true); threads.foreach(_.join(20000)); admin.close()
      println(s"LOST|steady sign-ins|$lost of 40 changes undone|${done.get} sign-ins, ${failed.get} failed")
    }
  }
}
