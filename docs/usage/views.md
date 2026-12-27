---
title: Views
---

# Views

Namespaces are rooms. A heavy wall means every workload there is restricted, a lighter one that some are,
and a dashed one that no policy restricts anything. Gateways lead in from the internet.

Lines are connections that policy permits. **Marks move along each line from the sender to the receiver.**
Solid is allowed, dashed is limited to some ports or addresses, dotted is unknown. Blocked paths are not
drawn.

## 3D

Where Napoli opens. The floor plan in layers, with gateways above the namespaces and the internet above
those. Drag to turn it; with the keyboard, use the arrow keys, `+`, `-` and `0`.

![The 3D view](../img/view-3d.png)

## Isometric

The same plan on one level, seen at an angle. Drag to move it.

![The isometric view](../img/view-isometric.png)

## Map

The plan from above, read from the internet on the left through gateways to namespaces. With **Show
workloads** on, zoom in for workloads, then pods.

![The map view](../img/view-map.png)

## Selecting

Point at a namespace, workload or gateway to highlight what can reach it and what it can reach; the rest
fades. **Click** it, or a pod, to select it. Everything it has no connection to then leaves the picture, and
the rest stays where it was. The selection holds, wherever the pointer goes, until you click on empty floor,
press `Esc` or use the **×** in the label at the top left that says what is selected. The panel on the right
describes it.

Point at a line to see its ports and the rules that decide it. Click it for the full explanation.

![A selected namespace, with the card of the line under the pointer](../img/selection.png)

## Showing less or more

Three options at the top right of the picture apply to all three overviews. All are off to begin with. On a
narrow screen they are folded under **View options**.

| Option | Off | On |
|---|---|---|
| **Show system namespaces** | `kube-*`, `openshift-*` and similar are left out | They are drawn too |
| **Show workloads** | Namespaces only, with one line for all connections between two of them | What is in each namespace, with a line for each connection |
| **Show unrelated workloads** | A selection leaves only what it connects to | The rest stays, faded |

**Show unrelated workloads** goes for everything without a connection to the selection: namespaces,
gateways and the internet as well as workloads. The internet stays when the selection is reached from it
through a gateway.

A line that stands for several connections shows the most open of them; point at it for the ports.

![The map with workloads shown](../img/show-workloads.png)

The box at the top filters every view by name: namespaces, workloads, kinds, pods, gateways and host names.
What matches stays, together with what it is connected to. The list of policies is filtered too.

The chips at the top left pick out namespaces that are exposed to the internet, can reach it, or are
unprotected.

## Focus

Select something and press **Details**. A namespace opens as a room with its workloads, what comes in on
the left and what goes out on the right. When there are many neighbours, lines stop at the wall. Every
connection is also listed as text below the picture.

![The focus view of a namespace](../img/focus-namespace.png)

If your system asks for reduced motion, the marks on the lines stand still. They still point from sender to
receiver.
