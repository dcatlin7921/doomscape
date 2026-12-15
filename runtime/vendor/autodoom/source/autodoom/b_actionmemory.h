#ifndef DOOMSCAPE_B_ACTIONMEMORY_H
#define DOOMSCAPE_B_ACTIONMEMORY_H

struct ev_action_t;
struct ev_instance_t;
struct line_t;
struct player_t;

int B_ActivateWithActionMemory(ev_action_t *action, ev_instance_t *instance);
void B_LoadActionMemory();
void B_ObserveActionMemory(const player_t &player);
bool B_HasActionMemory();
bool B_RemembersAction(const line_t &line);
void B_NoteRememberedAction(const line_t &line);

#endif
