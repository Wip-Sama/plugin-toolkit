# Something
- [ ] Plugin can add repo
- [ ] Plugin can depend on other plugins (for the interactive mode for now)
- [ ] Plugins Interactive mode breaks every update rigth now, if the SDUI changes event a little bit in a component taht was not used it fails to load, while this is fine for now we want to explode if this can be fixed to allow better backwards compatibility
- [ ] The navigation speed is pretty bad, more often tahn not the app stops for a second while navigating between views, we need to check why teh navigation is this way and if we can do something about it
- [x] The settings does not update the style properly when changing theme (they do once we reopen the settinns but not before)
- [x] When a single istance of the applciation is enforced with the lock instead of using a popup and a warnigng taht we cannot open a new istance we shoudl focus the already opened one so we have less errors and the user is taken directly to where he wants to be (open it if minimized or closed to icon)  
- [x] Pressing with left click on the icon when closed to icon should open the app  instead of using rigth click + open (teh rigth click can stay but single click shoudl open it)

- [ ] Scheduler with lite process that start with the os (or teh whole app when starting minimized) [discuss idea to alow for automatic stuff and notifications]
- [ ] Plugin modules, components of a plugin that are free to operate in the application, they need to be anebaled by the user teh first time then when teh app is started thy can operate in backgroudn and do their things [only a conceptuial idea for now]
- [ ] The CLI of the application is in a dire state, we need to strat  layign the groundwork for teh commands that we want to be able to do into it for managing everything and so on, we then need to define hoe flows and capabilities will be interactable from it 
- [x] Fix teh dropdown bottom spacing being bigger 
- [ ] Check if we a proper library exists for Smart Corners or we should implement one ourself to have consistent cornewrs padding indipendent

- [ ] Extract the skeleton of the application into a minimal application, so left pane, setting with search, app bar components navigation and overhaul teh base without board, plugins system and so on, teh bare minimum to have a desktop compose, material 3 themed wioth language application

# 5.0.0
- [ ] Time estimation for capabilities and flows, we already collect some data about each run now it's time to use it, we can ahve an estimate of teh expected time to do something and put it on screen the're lot's of statistical tools to make thie estimate as precise as possible with a growing number of runs. 
- [ ] Supports for the application to perform actions form teh contextual menu of teh os (so add entries), since teh main app does not really have many benefits from this by itself we should also think of a way for plugins to define their own interactions for teh contextual menu, maybe capabilities with gets preloaded and ran with input computed form taht action, we could also consider if these should be runnable into a lite environment offered byt the app to avoid starting the whole applciation of not, whiel plugins may define controls for the menu the items should be manageable by the main app
- [ ] Pipe cabapilities, rigth now we're doing teh output of one capability at a time then piping teh output into the next one, this is fine but for big files teh onyl viable processingoption is using scratch disk since processing one stage at a time may be too expensive on the memory, usually these things are handled with patterns like "Pipes and Filters", i'0d liek to brainstorm how we can have something similar or even this, interfaces we swoudl need to define and how we want them to interact, hoe teh pause/resume state should work, how they woudl interact with teh normal capabilities  

# Plugins
- [ ] Standalone plugins shouls support intertactive plugin views
- [ ] Standalone plugins should receive a bit of love, their GUI is a bit old, soe not follow material 3 properly and is a bit finicky in some aspect and does not perform taht well.