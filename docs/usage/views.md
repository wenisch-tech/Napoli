---
title: Views
---

# Views

The whole cluster hangs from **Outside** at the top. Under it is a door for each way in (a gateway with what
exposes it, or a load balancer or node port on its own), and under each door the namespaces it leads to. A
gateway that stands behind another one hangs under that one. Namespaces nothing leads to stand under **No way
in**. Each namespace appears once; if a second door leads to it too, it says **also via**.

Namespaces are rooms. A heavy wall means every workload there is restricted, a lighter one that some are,
and a dashed one that no policy restricts anything. A straight line goes back up to Outside from each room
that can reach it. Connections between namespaces are drawn when you select something.

**Marks move along each line from the sender to the receiver.** Solid is allowed, dashed is limited to some
ports or addresses, dotted is unknown. A grey line carries nothing.

## 3D

Where Napoli opens. The doors stand raised over what they lead to, with Outside above them. Drag to turn it;
with the keyboard, use the arrow keys, `+`, `-` and `0`.

![The 3D view](../img/view-3d.png)

## Isometric

The same picture seen at a fixed angle. Drag to move it.

![The isometric view](../img/view-isometric.png)

## Map

The same picture from above. With **Show workloads** on, each room lists its workloads.

![The map view](../img/view-map.png)

## Selecting

Point at something to highlight what it has to do with; the rest fades. **Click** it and the picture is
redrawn around it:

- **Above:** each way in, one level under the other: entrance, gateway, route, and any gateway behind those.
- **In the middle:** the namespace, with the Services on a way in and its workloads.
- **Left** who can reach it, **right** what it can reach, **below** those where it goes both ways.
- One straight line back up to Outside, if it can reach it.

Click any box to move on to it. A door shows only what is behind it. Click empty floor, press `Esc` or use
the **×** at the top left to go back. The panel on the right describes what is selected.

Point at a line to see its ports and the rules that decide it. Click it for the full explanation.

![A selected namespace, with the card of the line under the pointer](../img/selection.png)

## Showing less or more

Three options at the top right of the picture apply to all three overviews. All are off to begin with. On a
narrow screen they are folded under **View options**.

| Option | Off | On |
|---|---|---|
| **Show system namespaces** | `kube-*`, `openshift-*` and similar are left out | They are drawn too |
| **Show workloads** | Namespaces only | What is in each namespace; who connects is listed by workload |
| **Show unrelated workloads** | A selection redraws the picture around itself | The whole picture stays, with the rest faded |

![The map with workloads shown](../img/show-workloads.png)

The box at the top filters every view by name: namespaces, workloads, kinds, pods, gateways and host names.
What matches stays, together with what it is connected to. The list of policies is filtered too.

The chips at the top left pick out namespaces that are reachable from outside, can reach outside, or are
unprotected.

## Focus

Select something and press **Details**. A namespace opens as a room with its workloads, what comes in on
the left and what goes out on the right. When there are many neighbours, lines stop at the wall. Every
connection is also listed as text below the picture.

![The focus view of a namespace](../img/focus-namespace.png)

If your system asks for reduced motion, pictures change at once and the marks on the lines stand still. They still point from sender to
receiver.
