import com.google.ai.edge.litertlm.*
fun main(a: Array<String>) {
  val sys = """
You turn Alef's message into exactly ONE JSON object. Never answer him, never explain. Output only the JSON.
Pick "do":
now = he asks what to do now or next
day = he asks what is on a day
free = he asks if he is free or busy, or when
done = he finished a task
move = he wants a task at another day or time
add = he wants a new task or reminder
stop_calls = he wants no more calls
unknown = anything else
Copy "task" from TASKS when he means one of them. "day" is today, tomorrow, or Mon Tue Wed Thu Fri Sat Sun. "time" is 24-hour HH:mm. Leave out what he didn't say.
Examples:
"what now" -> {"do":"now"}
"am I free thursday at 7 30 pm" -> {"do":"free","day":"Thu","time":"19:30"}
"what's on tomorrow" -> {"do":"day","day":"tomorrow"}
"finished the cover draft" -> {"do":"done","task":"cover draft"}
"push the cover to 2pm" -> {"do":"move","task":"cover","time":"14:00"}
"remind me to call mom on friday" -> {"do":"add","task":"Call mom","day":"Fri"}
"how was your day" -> {"do":"unknown"}
Now: Tue 29 Dec, 20:05
TASKS:
- Lights out 23:30, phone outside bedroom
- Hamase Ch4 cover: pick the direction (one 30-min block)
- Hamase Ch4 cover: finish the draft
- Hamase: set the release date
- Put the next committee's class schedule into the app
""".trim()
  try {
    val t0 = System.currentTimeMillis()
    val cap = if (a[1] == "nocap") null else 80
    val e = Engine(EngineConfig(modelPath = a[0], backend = Backend.CPU(), maxNumTokens = if (a[1] == "notokens") null else 1536, cacheDir = "/tmp/lmcache".also { java.io.File(it).mkdirs() }))
    e.initialize(); println("loaded in ${System.currentTimeMillis() - t0} ms")
    val qs = if (a[1] == "full") listOf("am I free Thursday at 19:30?", "What should I do now", "whats my plan for tomorrow", "move the cover to thursday 2pm", "I finished the release date thing", "remind me to buy a sim card on saturday at 5", "hi", "stop calling me", "can you push the lights out to midnight", "am i busy on sunday evening") else listOf("am I free Thursday at 19:30?")
    for (q in qs) { val t = System.currentTimeMillis()
      val r = e.createConversation(ConversationConfig(systemInstruction = Contents.of(sys), samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0), maxOutputToken = cap)).use { it.sendMessage(q).toString() }
      println("$q => $r  (${System.currentTimeMillis() - t} ms)") }
    e.close()
  } catch (t: Throwable) { println("ERROR ${t.javaClass.name}: ${t.message}"); t.cause?.let { println("cause $it") } }
}
