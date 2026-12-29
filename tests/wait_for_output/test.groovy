hello = {
    new Thread({
      Thread.sleep(420)
      println "Create file foo.txt"
      // Write then rename so foo.txt appears atomically with its content. file() waits
      // for the file to exist, not for a writer to finish: writing foo.txt in place leaves
      // a window where it exists but is empty, which made this test fail sporadically
      File tmp = new File('foo.txt.tmp')
      tmp.text = 'hello'
      tmp.renameTo(new File('foo.txt'))
    }).start()

    assert file('foo.txt').text == 'hello'
}

run {
    hello
}
