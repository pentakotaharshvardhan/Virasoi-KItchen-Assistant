import 'package:cached_network_image/cached_network_image.dart';
import 'package:flutter/material.dart';
import 'package:provider/provider.dart';
import '../core/constants/app_colors.dart';
import '../core/utils/result.dart';
import '../models/recipe_model.dart';
import '../view_models/recipe_list_viewmodel.dart';

/// Shared delete confirmation flow used by Home, Recipe List, and Recipe Detail.
/// Returns `true` when the recipe was successfully removed from the user's account.
Future<bool> confirmAndDeleteRecipe(
    BuildContext context, RecipeModel recipe) async {
  final confirmed = await showDialog<bool>(
    context: context,
    builder: (dialogContext) => AlertDialog(
      title: const Text('Delete recipe?'),
      content: Text(
        'Remove "${recipe.title}" from your account? This cannot be undone.',
      ),
      actions: [
        TextButton(
          onPressed: () => Navigator.pop(dialogContext, false),
          child: const Text('Cancel'),
        ),
        FilledButton(
          style: FilledButton.styleFrom(backgroundColor: AppColors.error),
          onPressed: () => Navigator.pop(dialogContext, true),
          child: const Text('Delete'),
        ),
      ],
    ),
  );
  if (confirmed != true || !context.mounted) return false;

  final result =
      await context.read<RecipeListViewModel>().deleteRecipe(recipe.id);
  if (!context.mounted) return false;

  final messenger = ScaffoldMessenger.of(context);
  messenger.hideCurrentSnackBar();
  switch (result) {
    case Success():
      messenger.showSnackBar(
        SnackBar(content: Text('Deleted "${recipe.title}"')),
      );
      return true;
    case Failure(message: final message):
      messenger.showSnackBar(
        SnackBar(content: Text('Could not delete recipe: $message')),
      );
      return false;
  }
}

class RecipeCard extends StatelessWidget {
  final RecipeModel recipe;
  final VoidCallback onTap;
  final VoidCallback? onDelete;

  const RecipeCard({
    super.key,
    required this.recipe,
    required this.onTap,
    this.onDelete,
  });

  @override
  Widget build(BuildContext context) {
    return GestureDetector(
      onTap: onTap,
      child: Container(
        decoration: BoxDecoration(
          color: AppColors.surfaceCard,
          borderRadius: BorderRadius.circular(16),
          boxShadow: [
            BoxShadow(
              color: Colors.black.withOpacity(0.2),
              blurRadius: 10,
              offset: const Offset(0, 4),
            ),
          ],
        ),
        clipBehavior: Clip.antiAlias,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Stack(
              children: [
                Hero(
                  tag: 'recipe_image_${recipe.id}',
                  child: AspectRatio(
                    aspectRatio: 16 / 9,
                    child: recipe.coverImageUrl == null
                        ? Container(
                            decoration: BoxDecoration(
                              gradient: LinearGradient(
                                begin: Alignment.topLeft,
                                end: Alignment.bottomRight,
                                colors: [
                                  AppColors.surfaceElevated,
                                  AppColors.surface
                                ],
                              ),
                            ),
                            child: const Icon(Icons.restaurant_rounded,
                                color: AppColors.textMuted, size: 28),
                          )
                        : CachedNetworkImage(
                            imageUrl: recipe.coverImageUrl!,
                            fit: BoxFit.cover,
                            placeholder: (_, __) =>
                                Container(color: AppColors.surfaceElevated),
                            errorWidget: (_, __, ___) => Container(
                                color: AppColors.surfaceElevated,
                                child: const Icon(Icons.image_not_supported,
                                    color: AppColors.textMuted)),
                          ),
                  ),
                ),
                if (onDelete != null)
                  Positioned(
                    top: 6,
                    right: 6,
                    child: Tooltip(
                      message: 'Delete ${recipe.title}',
                      child: Material(
                        color: Colors.black.withValues(alpha: 0.55),
                        shape: const CircleBorder(),
                        clipBehavior: Clip.antiAlias,
                        child: InkWell(
                          onTap: onDelete,
                          child: const Padding(
                            padding: EdgeInsets.all(6),
                            child: Icon(
                              Icons.delete_outline_rounded,
                              color: Colors.white,
                              size: 16,
                            ),
                          ),
                        ),
                      ),
                    ),
                  ),
              ],
            ),
            Expanded(
              child: Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  mainAxisAlignment: MainAxisAlignment.spaceBetween,
                  children: [
                    Hero(
                      tag: 'recipe_title_${recipe.id}',
                      child: Material(
                        color: Colors.transparent,
                        child: Text(
                          recipe.title,
                          maxLines: 2,
                          overflow: TextOverflow.ellipsis,
                          style: const TextStyle(
                              fontSize: 13.5,
                              fontWeight: FontWeight.w700,
                              color: AppColors.textPrimary,
                              height: 1.2),
                        ),
                      ),
                    ),
                    Row(
                      children: [
                        const Icon(Icons.timer_outlined,
                            size: 12, color: AppColors.primary),
                        const SizedBox(width: 4),
                        Text(
                          '${recipe.totalTimeMinutes}m',
                          style: const TextStyle(
                              fontSize: 11,
                              fontWeight: FontWeight.w600,
                              color: AppColors.textSecondary),
                        ),
                        const Spacer(),
                        _buildSourceBadge(),
                      ],
                    ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }

  Widget _buildSourceBadge() {
    final source = recipe.source.toUpperCase();
    final isKitchen = source == 'AI' || source == 'AI_GENERATED';
    final label = source == 'ANCESTOR'
        ? 'FAMILY'
        : isKitchen
            ? 'KITCHEN'
            : 'OWN';
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 6, vertical: 2),
      decoration: BoxDecoration(
        color: (isKitchen ? AppColors.secondary : AppColors.primary)
            .withValues(alpha: 0.12),
        borderRadius: BorderRadius.circular(6),
        border: Border.all(
          color: (isKitchen ? AppColors.secondary : AppColors.primary)
              .withValues(alpha: 0.2),
          width: 0.5,
        ),
      ),
      child: Text(
        label,
        style: TextStyle(
          fontSize: 9,
          letterSpacing: 0.5,
          fontWeight: FontWeight.w800,
          color: isKitchen ? AppColors.secondary : AppColors.primary,
        ),
      ),
    );
  }
}
