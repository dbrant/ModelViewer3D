"""
Makes modifiers.blend, and prints what it should look like according to Blender, for BlendModelTest:

    blender -b --factory-startup -P modifiers_blend.py -- modifiers.blend

Every object has its own material, whose name is that of the object.
"""
import math
import sys

import bpy
from mathutils import Matrix, Vector

bpy.ops.wm.read_factory_settings(use_empty=True)
scene = bpy.context.scene
expected = []


def add_object(name, vertices, faces, location=(0, 0, 0), collection=scene.collection, visible=True):
    mesh = bpy.data.meshes.new(name)
    mesh.from_pydata(vertices, [], faces)
    obj = bpy.data.objects.new(name, mesh)
    obj.location = location
    collection.objects.link(obj)
    material = bpy.data.materials.new(name)
    mesh.materials.append(material)
    if visible:
        expected.append(obj)
    return obj


CUBE = ([(x, y, z) for x in (-1, 1) for y in (-1, 1) for z in (-1, 1)],
        [(0, 1, 3, 2), (4, 6, 7, 5), (0, 4, 5, 1), (2, 3, 7, 6), (0, 2, 6, 4), (1, 5, 7, 3)])
QUAD = ([(0, 0, 0), (1, 0, 0), (1, 1, 0), (0, 1, 0)], [(0, 1, 2, 3)])

obj = add_object('Subdivided', *CUBE)
modifier = obj.modifiers.new('Subdivision', 'SUBSURF')
modifier.render_levels = modifier.levels = 2
crease = obj.data.attributes.new('crease_edge', 'FLOAT', 'EDGE')
for i, edge in enumerate(obj.data.edges):
    # The edges of the bottom are entirely sharp, and one of the top is partly sharp.
    z = [obj.data.vertices[v].co.z for v in edge.vertices]
    crease.data[i].value = 1 if max(z) < 0 else 0
crease.data[[i for i, c in enumerate(crease.data) if c.value == 0][-1]].value = 0.4

obj = add_object('Mirrored', *QUAD, location=(5, 0, 0))
obj.modifiers.new('Mirror', 'MIRROR').use_axis = (True, True, False)

obj = add_object('Solid', *QUAD, location=(10, 0, 0))
modifier = obj.modifiers.new('Solidify', 'SOLIDIFY')
modifier.thickness = 0.5
modifier.offset = -1

obj = add_object('Repeated', *QUAD, location=(15, 0, 0))
modifier = obj.modifiers.new('Array', 'ARRAY')
modifier.count = 3
modifier.relative_offset_displace = (0, 1.5, 0)

obj = add_object('Morphed', *QUAD, location=(20, 0, 0))
obj.shape_key_add(name='Basis')
key = obj.shape_key_add(name='Raised')
for point in key.data:
    point.co.z += 2
key.value = 0.75

# A strip that's bent by the second of two bones.
obj = add_object('Bent', [(x, 0, z) for z in range(5) for x in (0, 1)], [(i * 2, i * 2 + 1, i * 2 + 3, i * 2 + 2) for i in range(4)],
                 location=(25, 0, 0))
armature = bpy.data.objects.new('Armature', bpy.data.armatures.new('Armature'))
armature.location = (25, 0, 0)
scene.collection.objects.link(armature)
bpy.context.view_layer.objects.active = armature
bpy.ops.object.mode_set(mode='EDIT')
for i, name in enumerate(('Lower', 'Upper')):
    bone = armature.data.edit_bones.new(name)
    bone.head = (0.5, 0, i * 2)
    bone.tail = (0.5, 0, i * 2 + 2)
armature.data.edit_bones['Upper'].parent = armature.data.edit_bones['Lower']
bpy.ops.object.mode_set(mode='OBJECT')
armature.pose.bones['Upper'].rotation_mode = 'XYZ'
armature.pose.bones['Upper'].rotation_euler = (math.radians(90), 0, 0)
for name, weights in (('Lower', (1, 1, 0.5, 0, 0)), ('Upper', (0, 0, 0.5, 1, 1))):
    group = obj.vertex_groups.new(name=name)
    for i, weight in enumerate(weights):
        if weight:
            group.add([i * 2, i * 2 + 1], weight, 'REPLACE')
modifier = obj.modifiers.new('Armature', 'ARMATURE')
modifier.object = armature
modifier.use_deform_preserve_volume = True

# An object whose parent is rotated, and scaled.
parent = bpy.data.objects.new('Parent', None)
parent.location = (30, 0, 0)
parent.rotation_euler = (0, 0, math.radians(90))
parent.scale = (2, 2, 2)
scene.collection.objects.link(parent)
obj = add_object('Child', *QUAD, location=(1, 0, 0))
obj.parent = parent

# A collection that's only shown by its instance.
parts = bpy.data.collections.new('Parts')
parts.instance_offset = (100, 0, 0)
obj = add_object('Instanced', *CUBE, location=(100, 0, 0), collection=parts, visible=False)
instance = bpy.data.objects.new('Instance', None)
instance.instance_type = 'COLLECTION'
instance.instance_collection = parts
instance.location = (35, 0, 0)
instance.scale = (-0.5, 0.5, 0.5)
scene.collection.objects.link(instance)

add_object('Hidden', *CUBE, visible=False).hide_render = True

# A textured quad, with a packed image.
obj = add_object('Textured', *QUAD, location=(40, 0, 0))
uvs = obj.data.uv_layers.new(name='Map')
for i, loop in enumerate(obj.data.loops):
    uvs.data[i].uv = obj.data.vertices[loop.vertex_index].co.xy
image = bpy.data.images.new('Image', 4, 4)
image.pixels = [1, 0, 0, 1] * 16
image.pack()
material = obj.data.materials[0]
if material.node_tree is None:
    material.use_nodes = True
tree = material.node_tree
texture = tree.nodes.new('ShaderNodeTexImage')
texture.image = image
tree.links.new(texture.outputs['Color'], tree.nodes['Principled BSDF'].inputs['Base Color'])

shader = bpy.data.objects['Solid'].data.materials[0].node_tree.nodes['Principled BSDF']
shader.inputs['Base Color'].default_value = (1, 0.214041, 0, 1)
shader.inputs['Roughness'].default_value = 0.25
shader.inputs['Alpha'].default_value = 0.5

bpy.ops.wm.save_as_mainfile(filepath=sys.argv[-1], compress=True)

depsgraph = bpy.context.evaluated_depsgraph_get()
to_y_up = Matrix(((1, 0, 0), (0, 0, 1), (0, -1, 0)))
for name, obj, transform in [(o.name, o, None) for o in expected] + [('Instanced', bpy.data.objects['Instanced'], None)]:
    evaluated = obj.evaluated_get(depsgraph)
    world = evaluated.matrix_world
    if name == 'Instanced':
        world = instance.matrix_world @ Matrix.Translation(-parts.instance_offset) @ Matrix.Translation(obj.location)
    mesh = evaluated.to_mesh()
    points = [to_y_up @ (world @ v.co) for v in mesh.vertices]
    mesh.calc_loop_triangles()
    area = 0
    normal = Vector()
    for triangle in mesh.loop_triangles:
        a, b, c = (points[i] for i in triangle.vertices)
        cross = (b - a).cross(c - a) / 2 * (-1 if world.determinant() < 0 else 1)
        area += cross.length
        normal += cross
    print('check(model, "%s", %d, %.4ff, %s);  // sum of normals %s' % (
        name, len(mesh.loop_triangles), area,
        ', '.join('%.4ff' % f(p[k] for p in points) for f in (min, max) for k in range(3)), tuple(round(x, 3) for x in normal)))
